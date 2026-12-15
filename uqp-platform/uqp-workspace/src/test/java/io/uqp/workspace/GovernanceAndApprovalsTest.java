package io.uqp.workspace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.javalin.Javalin;
import io.uqp.workspace.WorkspaceConfig.GovernanceConfig;
import io.uqp.workspace.auth.SecurityGuards;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.domain.engineering.AirflowClient;
import io.uqp.workspace.domain.engineering.EngineeringRoutes;
import io.uqp.workspace.domain.engineering.EngineeringService;
import io.uqp.workspace.domain.engineering.EngineeringStore;
import io.uqp.workspace.domain.engineering.JobTaskPreflight;
import io.uqp.workspace.domain.engineering.QualityBinding;
import io.uqp.workspace.domain.governance.ApprovalService;
import io.uqp.workspace.domain.governance.ApprovalStore;
import io.uqp.workspace.domain.engineering.EtlRunnerRoutes;
import io.uqp.workspace.domain.governance.EtlRelease;
import io.uqp.workspace.domain.governance.GitReleaseService;
import io.uqp.workspace.domain.governance.GitReviewAdapter;
import io.uqp.workspace.domain.governance.GovernanceRoutes;
import io.uqp.workspace.domain.governance.PrincipalStore;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import io.uqp.workspace.store.WorkspaceStore;
import io.uqp.workspace.support.ResourceAclService;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import redis.clients.jedis.UnifiedJedis;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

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
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_PG_URL", matches = "jdbc:postgresql:.+")
class GovernanceAndApprovalsTest
{
    private static final String OA_SECRET = "test-enterprise-oa-hmac-secret-32b";
    private static final String TOKEN_PREFIX = "fixture-sso-";

    private record TableCheck(String authorization, String sql) {}

    private final HttpClient http = HttpClient.newHttpClient();
    private final String runnerToken = UUID.randomUUID().toString();
    private final List<String> executedSqls = new CopyOnWriteArrayList<>();
    private final List<JsonNode> airflowConfs = new CopyOnWriteArrayList<>();
    private final List<TableCheck> tableChecks = new CopyOnWriteArrayList<>();
    private volatile boolean denyTableAccess;
    private volatile Runnable onTableCheck = () -> {};
    private HttpServer mockUpstream;
    private Javalin app;
    private Jdbi jdbi;
    private WorkspaceStore store;
    private EngineeringStore engStore;
    private PrincipalStore principalStore;
    private ApprovalStore approvalStore;
    private ApprovalService approvalService;
    private GitReleaseService gitReleases;
    private UnifiedJedis redis;
    private String schema;
    private String upUrl;
    private String baseUrl;
    private String aliceCookie;
    private String leadCookie;
    private String otherTenantCookie;

    @BeforeEach
    void setup(@TempDir Path temp)
            throws Exception
    {
        executedSqls.clear();
        airflowConfs.clear();
        schema = "ws_gov_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String pgUrl = System.getenv("UQP_WORKSPACE_TEST_PG_URL");
        String pgUser = System.getenv().getOrDefault("UQP_WORKSPACE_TEST_PG_USER",
                System.getenv().getOrDefault("UQP_TEST_PG_USER", "uqp_workspace_app"));
        String pgPass = System.getenv().getOrDefault("UQP_WORKSPACE_TEST_PG_PASSWORD",
                System.getenv().getOrDefault("UQP_TEST_PG_PASSWORD", "uqp_workspace_pwd"));
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(pgUrl + (pgUrl.contains("?") ? "&" : "?") + "currentSchema=" + schema);
        ds.setUser(pgUser);
        ds.setPassword(pgPass);
        jdbi = Jdbi.create(ds);
        jdbi.useHandle(h -> h.execute("CREATE SCHEMA " + schema));
        Flyway.configure().dataSource(ds).schemas(schema).locations("classpath:db/migration").load().migrate();

        mockUpstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // SSO introspect
        mockUpstream.createContext("/oauth2/introspect", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String account = body.replace("token=" + TOKEN_PREFIX, "").trim();
            reply(ex, 200, WorkspaceJson.write(Map.of("active", true, "sub", account, "aud", "uqp-gateway", "exp", 2500000000L)));
        });
        // Console internal identity + service-accounts
        mockUpstream.createContext("/internal/v1/workspace/identity/", ex -> {
            String p = ex.getRequestURI().getPath();
            String user = p.substring(p.lastIndexOf('/') + 1);
            String tenant = "bob_other".equals(user) ? "finance" : "sales";
            boolean isAdmin = "lead".equals(user) || "lead2".equals(user);
            reply(ex, 200, WorkspaceJson.write(Map.of(
                    "account", user,
                    "deptPath", List.of("D0", "D_" + tenant.toUpperCase()),
                    "tenant", tenant,
                    "tenantName", tenant,
                    "trinoQuota", 10,
                    "sparkQuota", 5,
                    "platformAdmin", "lead2".equals(user),
                    "adminTenants", isAdmin ? List.of(tenant) : "finance_lead".equals(user) ? List.of("finance") : List.of())));
        });
        mockUpstream.createContext("/internal/v1/workspace/service-accounts", ex -> {
            String q = ex.getRequestURI().getQuery();
            String t = q != null && q.contains("tenant=sales") ? "sales" : "finance";
            List<Map<String, Object>> sas = "sales".equals(t)
                    ? List.of(Map.of("account", "sa-sales-etl", "ownerId", "lead", "workload", "ETL", "status", "ACTIVE"))
                    : List.of();
            reply(ex, 200, WorkspaceJson.write(Map.of("tenant", t, "serviceAccounts", sas)));
        });
        // Gateway authorize + /v1/statement
        mockUpstream.createContext("/uqp/v1/authorize", ex -> {
            String authz = ex.getRequestHeaders().getFirst("Authorization");
            JsonNode request = WorkspaceJson.tryParse(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            tableChecks.add(new TableCheck(authz, request.path("sql").asText()));
            onTableCheck.run();
            if (denyTableAccess) {
                reply(ex, 403, WorkspaceJson.write(Map.of("code", "TABLE_DENIED", "message", "Table access revoked")));
                return;
            }
            String acct = authz == null ? "" : authz.replace("Bearer " + TOKEN_PREFIX, "");
            String ten = "bob_other".equals(acct) ? "finance" : "sales";
            String fp = "a".repeat(64);
            reply(ex, 200, WorkspaceJson.write(Map.of(
                    "allowed", true,
                    "account", acct,
                    "tenant", ten,
                    "fingerprint", fp)));
        });
        mockUpstream.createContext("/v1/statement", ex -> {
            String sql = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            executedSqls.add(sql);
            boolean multiRowSelect = sql.toUpperCase().contains("EXPORT_ROWS");
            List<List<Object>> rows = multiRowSelect
                    ? List.of(List.of(1, "A"), List.of(2, "B"), List.of(3, "C"))
                    : List.of(List.of(1));
            List<Map<String, Object>> cols = multiRowSelect
                    ? List.of(Map.of("name", "id", "type", "bigint"), Map.of("name", "val", "type", "varchar"))
                    : List.of(Map.of("name", "ok", "type", "bigint"));
            reply(ex, 200, WorkspaceJson.write(Map.of(
                    "id", "q-" + UUID.randomUUID().toString().substring(0, 8),
                    "columns", cols,
                    "data", rows,
                    "stats", Map.of("state", "FINISHED"))));
        });
        // Airflow DAG trigger
        mockUpstream.createContext("/auth/token", ex -> reply(ex, 201, "{\"access_token\":\"shared-token\"}"));
        mockUpstream.createContext("/api/v2/dags/shared", ex -> {
            if (!"Bearer shared-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                reply(ex, 401, "{}");
                return;
            }
            String path = ex.getRequestURI().getPath();
            if ("POST".equals(ex.getRequestMethod()) && path.endsWith("/dagRuns")) {
                JsonNode req = WorkspaceJson.tryParse(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                if (!req.path("logical_date").isNull()) {
                    reply(ex, 422, "{}");
                    return;
                }
                airflowConfs.add(req.path("conf"));
                reply(ex, 200, WorkspaceJson.write(Map.of("dag_id", "shared", "dag_run_id", req.path("dag_run_id").asText("r1"), "state", "queued")));
            }
            else if (path.contains("/taskInstances")) {
                reply(ex, 200, WorkspaceJson.write(Map.of("task_instances", List.of())));
            }
            else if (path.contains("/dagRuns/")) {
                String runId = path.substring(path.lastIndexOf('/') + 1);
                reply(ex, 200, WorkspaceJson.write(Map.of("dag_id", "shared", "dag_run_id", runId, "state", "success")));
            }
            else {
                reply(ex, 200, WorkspaceJson.write(Map.of("dag_id", "shared", "is_stale", false,
                        "has_import_errors", false, "is_paused", false, "scheduling_state", "active")));
            }
        });
        mockUpstream.start();

        upUrl = "http://127.0.0.1:" + mockUpstream.getAddress().getPort();
        Path tokFile = Files.writeString(temp.resolve("tok"), "internal-ws-tok");
        ConsoleInternalClient console = new ConsoleInternalClient(upUrl, tokFile, http);
        String redisUri = System.getenv("UQP_WORKSPACE_TEST_REDIS_URI");
        if (redisUri != null && !redisUri.isBlank()) {
            redis = WorkspaceApp.openRedis(redisUri, new GenericObjectPoolConfig<>(), 2000);
        }
        WorkspaceAuth auth = new WorkspaceAuth(new byte[32], null, redis, console, upUrl + "/oauth2/introspect", "uqp-gateway", http, Clock.systemUTC());
        store = new WorkspaceStore(jdbi);
        TrinoStatementBridge bridge = new TrinoStatementBridge(
                upUrl, Set.of("127.0.0.1"), http, jdbi, 500, 300, temp.resolve("spills"));
        engStore = new EngineeringStore(jdbi);
        AirflowClient airflow = new AirflowClient(new WorkspaceConfig.AirflowConfig(upUrl, "af", "af", "shared", upUrl), http);
        JobTaskPreflight preflight = new JobTaskPreflight(store, auth, bridge, airflow, null, engStore);
        principalStore = new PrincipalStore(jdbi);
        approvalStore = new ApprovalStore(jdbi);
        GovernanceConfig govCfg = new GovernanceConfig(
                true, true, 2L, true, 24, Set.of("sandbox", "tmp"), "", OA_SECRET);
        approvalService = new ApprovalService(
                principalStore, approvalStore, store, engStore, preflight,
                auth, bridge, null, http, govCfg, "https://idp.corp.internal");
        EngineeringService engService = new EngineeringService(
                engStore, store, auth, bridge, airflow, null, null, preflight, approvalService, principalStore);

        SecurityGuards guards = new SecurityGuards(false, 1000, false, null, null);
        var runnerRoutes = new EtlRunnerRoutes(auth, jdbi, () -> gitReleases, WorkspaceJson.write(List.of(
                Map.of("tenant", "sales", "servicePrincipalClientId", "sa-sales-etl",
                        "tokenSha256", ApprovalStore.sha256Hex(runnerToken)))));
        app = WorkspaceApp.createServer(
                auth, store, bridge, console, null, jdbi, null,
                upUrl, "", List.of(
                        new EngineeringRoutes(auth, engStore, engService, runnerRoutes)::register,
                        runnerRoutes::register,
                        new GovernanceRoutes(auth, principalStore, approvalStore, approvalService, console, "https://idp.corp.internal")::register),
                null, guards, new ResourceAclService(jdbi), null, null,
                principalStore, approvalService, "https://idp.corp.internal",
                cfg -> {});
        app.start(0);
        baseUrl = "http://127.0.0.1:" + app.port();

        aliceCookie = loginCookie("alice");
        leadCookie = loginCookie("lead");
        otherTenantCookie = loginCookie("bob_other");
    }

    @AfterEach
    void teardown()
    {
        if (gitReleases != null) gitReleases.close();
        if (app != null) app.stop();
        if (mockUpstream != null) mockUpstream.stop(0);
        if (redis != null) {
            redis.close();
            redis = null;
        }
        if (jdbi != null && schema != null) {
            jdbi.useHandle(h -> h.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE"));
        }
    }

    @Test
    void tenantAdminRegistersSuspendsAndReactivatesServicePrincipal()
            throws Exception
    {
        String clientId = "sa-sales-orders";
        var registration = Map.of("oauthClientId", clientId, "account", "orders-etl", "displayName", "订单处理");
        assertEquals(403, post("/ws/api/v1/principals/service", aliceCookie, registration).statusCode());
        var created = post("/ws/api/v1/principals/service", leadCookie, registration);
        assertEquals(201, created.statusCode(), created.body());
        JsonNode principal = WorkspaceJson.tryParse(created.body());
        String id = principal.path("id").asText();
        assertFalse(id.isBlank());
        assertEquals("sales", principal.path("tenantId").asText());
        assertEquals("SERVICE_PRINCIPAL", principal.path("kind").asText());
        assertEquals(clientId, principal.path("oauthClientId").asText());
        assertEquals("orders-etl", principal.path("account").asText());
        assertEquals("lead", principal.path("ownerAccount").asText());
        assertEquals("ACTIVE", principal.path("status").asText());

        String path = "/ws/api/v1/principals/" + id + "/status";
        assertEquals(403, put(path, aliceCookie, Map.of("status", "SUSPENDED")).statusCode());
        for (String status : List.of("SUSPENDED", "ACTIVE")) {
            var changed = put(path, leadCookie, Map.of("status", status));
            assertEquals(200, changed.statusCode(), changed.body());
            JsonNode updated = WorkspaceJson.tryParse(changed.body());
            assertEquals(id, updated.path("id").asText());
            assertEquals(status, updated.path("status").asText());
            var list = get("/ws/api/v1/principals?kind=SERVICE_PRINCIPAL", leadCookie);
            assertEquals(200, list.statusCode(), list.body());
            JsonNode persisted = WorkspaceJson.tryParse(list.body()).path("principals").valueStream()
                    .filter(row -> id.equals(row.path("id").asText())).findFirst().orElseThrow();
            assertEquals(status, persisted.path("status").asText());
            assertEquals(clientId, persisted.path("oauthClientId").asText());
        }
        var other = get("/ws/api/v1/principals?kind=SERVICE_PRINCIPAL", otherTenantCookie);
        assertEquals(200, other.statusCode(), other.body());
        assertFalse(WorkspaceJson.tryParse(other.body()).path("principals").findValuesAsText("id").contains(id));
    }

    @Test
    void principalsSyncFromEnterpriseAndSupportServicePrincipalHandover()
            throws Exception
    {
        HttpResponse<String> listResp = get("/ws/api/v1/principals", leadCookie);
        assertEquals(200, listResp.statusCode());
        JsonNode list = WorkspaceJson.tryParse(listResp.body()).path("principals");
        // Includes alice & lead (auto-upserted on login) + sa-sales-etl (synced from Console)
        boolean foundUser = false;
        boolean foundSyncedSp = false;
        String alicePid = null;
        String spId = null;
        for (JsonNode p : list) {
            if ("USER".equals(p.path("kind").asText()) && "alice".equals(p.path("account").asText())) {
                foundUser = true;
                alicePid = p.path("id").asText();
                assertEquals("https://idp.corp.internal", p.path("oauthIssuer").asText());
            }
            if ("SERVICE_PRINCIPAL".equals(p.path("kind").asText()) && "sa-sales-etl".equals(p.path("account").asText())) {
                foundSyncedSp = true;
                spId = p.path("id").asText();
            }
        }
        assertTrue(foundUser && foundSyncedSp, "Expected enterprise USER and Console-synced SERVICE_PRINCIPAL");

        // Owner handover to alice
        HttpResponse<String> transfer = put("/ws/api/v1/principals/" + spId + "/owner", leadCookie,
                Map.of("ownerPrincipalId", alicePid));
        assertEquals(200, transfer.statusCode());
        assertEquals(alicePid, WorkspaceJson.tryParse(transfer.body()).path("ownerPrincipalId").asText());

        // Cross-tenant isolation: finance user cannot touch sales principal
        HttpResponse<String> cross = put("/ws/api/v1/principals/" + spId + "/status", otherTenantCookie,
                Map.of("status", "SUSPENDED"));
        assertEquals(403, cross.statusCode());
    }

    @Test
    void administrativeScopeDoesNotFollowAnAccountIntoAnotherTenant()
            throws Exception
    {
        String cookie = loginCookie("finance_lead");
        JsonNode session = WorkspaceJson.tryParse(get("/ws/api/v1/session", cookie).body());
        assertEquals("member", session.path("role").asText());
        assertEquals("finance", session.at("/adminTenants/0").asText());
        assertEquals("tenant_admin", WorkspaceJson.tryParse(get("/ws/api/v1/session", leadCookie).body()).path("role").asText());
        HttpResponse<String> request = post("/ws/api/v1/approvals", aliceCookie, Map.of(
                "kind", "TABLE_DDL", "reason", "review scope",
                "payload", Map.of("engine", "TRINO", "cid", "10", "catalog", "lake", "schema", "sales",
                        "sql", "ALTER TABLE lake.sales.orders ADD COLUMN reviewed BIGINT")));
        assertEquals(201, request.statusCode(), request.body());
        String path = "/ws/api/v1/approvals/" + WorkspaceJson.tryParse(request.body()).path("id").asText();
        assertEquals(403, get(path, cookie).statusCode());
        assertEquals(403, post(path + "/approve", cookie, Map.of()).statusCode());
        assertEquals(200, post(path + "/approve", leadCookie, Map.of("comment", "ok")).statusCode());
    }

    @Test
    void trinoEndpointsRejectOtherEnginesAfterAccessChecksAndKeepCatalogRouting() throws Exception
    {
        String statements = "/ws/api/v1/statements";
        String queries = "/ws/api/v1/queries";
        String viewer = loginCookie("viewer");
        var body = WorkspaceJson.MAPPER.createObjectNode().put("name", "维测统计").put("sql", "SELECT 1")
                .put("cid", "10").put("catalog", "mysql").put("readOnly", true);
        assertEquals(401, post(statements, null, body.put("engine", "SPARK")).statusCode());
        for (String engine : List.of(" spark ", "MYSQL", "unknown")) {
            body.put("engine", engine);
            var direct = post(statements, aliceCookie, body);
            assertEquals(400, direct.statusCode(), direct.body());
            assertEquals("UNSUPPORTED_ENGINE", WorkspaceJson.tryParse(direct.body()).path("code").asText());
            var saved = post(queries, aliceCookie, body);
            assertEquals(201, saved.statusCode(), saved.body());
            String path = queries + "/" + WorkspaceJson.tryParse(saved.body()).get("id").asText() + "/run";
            assertEquals(403, post(path, viewer, Map.of()).statusCode());
            assertEquals(404, post(path, otherTenantCookie, Map.of()).statusCode());
            var replay = post(path, aliceCookie, Map.of());
            assertEquals(400, replay.statusCode(), replay.body());
            assertEquals("UNSUPPORTED_ENGINE", WorkspaceJson.tryParse(replay.body()).path("code").asText());
        }
        body.putArray("engine").add("SPARK");
        assertEquals(400, post(statements, aliceCookie, body).statusCode());
        assertEquals(400, post(queries, aliceCookie, body).statusCode());
        for (String operation : List.of("schemas", "tables", "columns", "preview")) {
            var metadata = get("/ws/api/v1/catalogs/10/" + operation
                    + "?engine=SPARK&catalog=mysql&schema=daily&table=sales", aliceCookie);
            assertEquals(400, metadata.statusCode(), metadata.body());
            assertEquals("UNSUPPORTED_ENGINE", WorkspaceJson.tryParse(metadata.body()).path("code").asText());
        }
        assertTrue(tableChecks.isEmpty());
        assertTrue(executedSqls.isEmpty());

        // Valid engine defaults still reach the normal table authorization gate.
        denyTableAccess = true;
        body.remove("engine");
        assertEquals(403, post(statements, aliceCookie, body).statusCode());
        assertEquals(403, post(statements, aliceCookie, body.putNull("engine")).statusCode());
        assertEquals(403, post(statements, aliceCookie, body.put("engine", " ")).statusCode());
        assertEquals(403, post(statements, aliceCookie, body.put("engine", " TrInO ")).statusCode());
        assertEquals(4, tableChecks.size());
        assertTrue(executedSqls.isEmpty());

        denyTableAccess = false;
        mockUpstream.createContext("/uqp/v1/catalogs", ex -> reply(ex, 200, """
                [{"cid":"10","catalog":"mysql","engine":"TRINO"}]
                """));
        var saved = post(queries, aliceCookie, body);
        assertEquals(201, saved.statusCode(), saved.body());
        String path = queries + "/" + WorkspaceJson.tryParse(saved.body()).get("id").asText() + "/run";
        body.putObject("engine").put("name", "SPARK");
        assertEquals(400, put(path.substring(0, path.length() - 4), aliceCookie, body).statusCode());
        var replay = post(path, aliceCookie, Map.of());
        assertEquals(202, replay.statusCode(), replay.body());
        JsonNode run = WorkspaceJson.tryParse(replay.body());
        assertEquals("TRINO", run.path("engine").asText());
        assertEquals("mysql", run.path("catalog").asText());
        String poll = statements + "/" + run.get("id").asText();
        for (int i = 0; i < 100 && "RUNNING".equals(run.path("status").asText()); i++) {
            Thread.sleep(30);
            run = WorkspaceJson.tryParse(get(poll, aliceCookie).body());
        }
        assertEquals("SUCCEEDED", run.path("status").asText(), run.toString());
        assertEquals(List.of("SELECT 1"), executedSqls);
    }

    @Test
    void icebergDdlApprovalEnforcesGateSodAntiTamperAndSingleExecution()
            throws Exception
    {
        // 1. Production Iceberg ALTER TABLE blocked in direct statement submission
        String icebergSql = "ALTER TABLE lake.sales.orders SET PROPERTIES partitioning = ARRAY['day(created_at)'], format_version = 2";
        HttpResponse<String> blocked = post("/ws/api/v1/statements", aliceCookie,
                Map.of("cid", "10", "catalog", "lake", "schema", "sales", "sql", icebergSql, "readOnly", false));
        assertEquals(403, blocked.statusCode());
        assertEquals("DDL_APPROVAL_REQUIRED", WorkspaceJson.tryParse(blocked.body()).path("code").asText());

        // 2. Sandbox CREATE TABLE bypasses approval gate
        HttpResponse<String> sandboxOk = post("/ws/api/v1/statements", aliceCookie,
                Map.of("cid", "10", "catalog", "lake", "schema", "sandbox_alice", "sql", "CREATE TABLE sandbox_alice.t1 (id bigint)", "readOnly", false));
        assertEquals(202, sandboxOk.statusCode());

        // 3. Submit TABLE_DDL approval
        HttpResponse<String> sub = post("/ws/api/v1/approvals", aliceCookie, Map.of(
                "kind", "TABLE_DDL",
                "reason", "演进 Iceberg 分区字段",
                "payload", Map.of("engine", "TRINO", "cid", "10", "catalog", "lake", "schema", "sales", "sql", icebergSql)));
        assertEquals(201, sub.statusCode());
        String aprId = WorkspaceJson.tryParse(sub.body()).path("id").asText();
        assertEquals("HIGH", WorkspaceJson.tryParse(sub.body()).path("riskLevel").asText());

        // The reviewer finds the submitted request in the built-in queue.
        var inbox = get("/ws/api/v1/approvals?scope=pending", leadCookie);
        assertEquals(200, inbox.statusCode(), inbox.body());
        assertTrue(WorkspaceJson.tryParse(inbox.body()).path("approvals").valueStream()
                .anyMatch(row -> aprId.equals(row.path("id").asText()) && "PENDING".equals(row.path("status").asText())));

        // 4. Separation of Duties: lead submits own DDL and cannot self-approve
        HttpResponse<String> leadSelf = post("/ws/api/v1/approvals", leadCookie, Map.of(
                "kind", "TABLE_DDL",
                "reason", "自提测试",
                "payload", Map.of("engine", "TRINO", "cid", "10", "catalog", "lake", "schema", "sales", "sql", "DROP TABLE lake.sales.old_tmp")));
        String selfId = WorkspaceJson.tryParse(leadSelf.body()).path("id").asText();
        HttpResponse<String> selfApprove = post("/ws/api/v1/approvals/" + selfId + "/approve", leadCookie, Map.of("comment", "ok"));
        assertEquals(403, selfApprove.statusCode());
        assertEquals("SELF_APPROVAL_DENIED", WorkspaceJson.tryParse(selfApprove.body()).path("code").asText());

        // 5. Lead approves alice's Iceberg DDL and alice executes
        HttpResponse<String> approved = post("/ws/api/v1/approvals/" + aprId + "/approve", leadCookie, Map.of("comment", "同意演进"));
        assertEquals(200, approved.statusCode());
        assertEquals("APPROVED", WorkspaceJson.tryParse(approved.body()).path("status").asText());

        executedSqls.clear();
        HttpResponse<String> exec = post("/ws/api/v1/approvals/" + aprId + "/execute", aliceCookie, Map.of());
        assertEquals(200, exec.statusCode());
        assertEquals("EXECUTED", WorkspaceJson.tryParse(exec.body()).path("status").asText());
        assertTrue(executedSqls.stream().anyMatch(s -> s.contains("SET PROPERTIES partitioning")));

        // 6. Replay blocked (409)
        HttpResponse<String> replay = post("/ws/api/v1/approvals/" + aprId + "/execute", aliceCookie, Map.of());
        assertEquals(409, replay.statusCode());
        assertEquals("APPROVAL_ALREADY_USED", WorkspaceJson.tryParse(replay.body()).path("code").asText());

        // 7. Audit row carries principal_id, oauth_sub, approval_id
        HttpResponse<String> audit = get("/ws/api/v1/audit?limit=20", leadCookie);
        JsonNode logs = WorkspaceJson.tryParse(audit.body()).path("logs");
        boolean foundExecAudit = false;
        for (JsonNode row : logs) {
            if ("APPROVAL_EXECUTE".equals(row.path("action").asText()) && aprId.equals(row.path("approvalId").asText())) {
                foundExecAudit = true;
                assertFalse(row.path("principalId").asText("").isBlank());
                assertEquals("alice", row.path("oauthSub").asText());
            }
        }
        assertTrue(foundExecAudit, "Audit trail must record principalId, oauthSub, and approvalId");
    }

    @Test
    void approvedIngestionPipelineDispatchesOnceToAirflowWithTheBoundServicePrincipal() throws Exception
    {
        String pipelines = "/ws/api/v1/ingestion/pipelines";
        var created = post(pipelines, aliceCookie, Map.of(
                "name", "订单接入", "connectorType", "TRINO_SYNC", "targetCid", "10", "targetEngine", "TRINO",
                "targetCatalog", "lake", "targetSchema", "sales", "targetTable", "orders_daily"));
        assertEquals(201, created.statusCode(), created.body());
        String id = WorkspaceJson.tryParse(created.body()).get("id").asText();
        String trigger = pipelines + "/" + id + "/trigger";
        var principals = get("/ws/api/v1/principals?kind=SERVICE_PRINCIPAL", leadCookie);
        String sp = WorkspaceJson.tryParse(principals.body()).at("/principals/0/id").asText();
        var submitted = post("/ws/api/v1/approvals", aliceCookie, Map.of(
                "kind", "DATA_INGESTION", "reason", "上线订单接入",
                "payload", Map.of("mode", "PIPELINE", "pipelineId", id, "servicePrincipalId", sp)));
        assertEquals(201, submitted.statusCode(), submitted.body());
        var approval = WorkspaceJson.tryParse(submitted.body());
        String approvalId = approval.get("id").asText();
        String ticket = "/ws/api/v1/approvals/" + approvalId;
        assertEquals(200, post(ticket + "/approve", leadCookie, Map.of("comment", "允许上线")).statusCode());
        var blocked = post(trigger, aliceCookie, Map.of());
        assertEquals(403, blocked.statusCode(), blocked.body());
        assertEquals("INGESTION_APPROVAL_REQUIRED", WorkspaceJson.tryParse(blocked.body()).path("code").asText());

        var activated = post(ticket + "/execute", aliceCookie, Map.of());
        assertEquals(200, activated.statusCode(), activated.body());
        assertEquals("EXECUTED", WorkspaceJson.tryParse(activated.body()).path("status").asText());
        assertEquals(403, post(trigger, loginCookie("viewer"), Map.of()).statusCode());
        assertEquals(404, post(trigger, otherTenantCookie, Map.of()).statusCode());
        assertTrue(airflowConfs.isEmpty());

        var triggered = post(trigger, aliceCookie, Map.of());
        assertEquals(200, triggered.statusCode(), triggered.body());
        JsonNode run = WorkspaceJson.tryParse(triggered.body());
        assertEquals(id, run.path("id").asText());
        assertEquals("RUNNING", run.path("status").asText());
        assertEquals(approvalId, run.path("approvedApprovalId").asText());
        assertEquals(approval.get("payloadSha256"), run.get("approvedPayloadSha256"));
        assertEquals(1, airflowConfs.size());
        assertEquals(WorkspaceJson.MAPPER.valueToTree(Map.of(
                "pipelineId", id, "pipelineName", "订单接入", "tenant", "sales", "connectorType", "TRINO_SYNC",
                "servicePrincipalId", sp, "servicePrincipalClientId", "sa-sales-etl",
                "targetTable", "orders_daily", "tasks", List.of())), airflowConfs.getFirst());
        assertTrue(executedSqls.isEmpty());
        var persisted = WorkspaceJson.tryParse(get(pipelines, aliceCookie).body()).at("/pipelines/0");
        assertEquals(id, persisted.path("id").asText());
        assertEquals("RUNNING", persisted.path("status").asText());
        assertTrue(persisted.hasNonNull("lastRunAt"));
        var events = WorkspaceJson.tryParse(get("/ws/api/v1/audit?limit=20", leadCookie).body()).path("logs")
                .valueStream().filter(event -> "INGESTION_TRIGGER".equals(event.path("action").asText())).toList();
        assertEquals(1, events.size());
        var event = events.getFirst();
        assertEquals(id, event.path("resourceId").asText());
        assertEquals(approvalId, event.path("approvalId").asText());
        assertEquals(sp, event.at("/detail/servicePrincipalId").asText());
        assertEquals("shared", event.at("/detail/airflowDagId").asText());
        String runId = event.at("/detail/airflowRunId").asText();
        assertTrue(runId.startsWith("uqp_ing_") && run.path("lastMessage").asText().contains(runId));
    }

    @Test
    void overwriteValidatesAllBatchesBeforeAnySqlEvenForLegacyApprovals()
            throws Exception
    {
        List<List<String>> rows = new java.util.ArrayList<>(java.util.Collections.nCopies(200, List.of("42")));
        rows.add(List.of("invalid"));
        Map<String, Object> payload = Map.of(
                "mode", "FILE_UPLOAD", "fileName", "old.csv", "targetEngine", "TRINO", "targetCid", "10",
                "targetCatalog", "lake", "targetSchema", "sales", "targetTable", "dim_channel", "writeMode", "OVERWRITE",
                "columns", List.of(Map.of("name", "id", "type", "BIGINT")), "rows", rows);
        Map<String, Object> submission = Map.of("kind", "DATA_INGESTION", "reason", "覆盖导入", "payload", payload);
        executedSqls.clear();
        HttpResponse<String> rejected = post("/ws/api/v1/approvals", aliceCookie, submission);
        assertEquals(400, rejected.statusCode(), rejected.body());
        assertEquals("INVALID_VALUE", WorkspaceJson.tryParse(rejected.body()).path("code").asText());
        assertTrue(executedSqls.isEmpty());

        rows.removeLast();
        HttpResponse<String> valid = post("/ws/api/v1/approvals", aliceCookie, submission);
        assertEquals(201, valid.statusCode(), valid.body());
        String id = WorkspaceJson.tryParse(valid.body()).path("id").asText();
        String path = "/ws/api/v1/approvals/" + id;
        // Emulate an upload accepted before the all-batches validation was introduced.
        rows.add(List.of("invalid"));
        String json = ApprovalStore.canonicalJson(payload);
        jdbi.useHandle(h -> h.execute("UPDATE ws_approval SET payload_json=?,payload_sha256=? WHERE id=?",
                json, ApprovalStore.sha256Hex(json), id));
        assertEquals(200, post(path + "/approve", leadCookie, Map.of("comment", "ok")).statusCode());
        executedSqls.clear();
        HttpResponse<String> execution = post(path + "/execute", aliceCookie, Map.of());
        assertEquals(400, execution.statusCode(), execution.body());
        assertEquals("INVALID_VALUE", WorkspaceJson.tryParse(execution.body()).path("code").asText());
        assertTrue(executedSqls.isEmpty(), "No TRUNCATE or INSERT is allowed before all rows pass");
    }

    @Test
    void overwriteChecksActualTrinoTargetTypesBeforeTruncating()
            throws Exception
    {
        mockUpstream.removeContext("/v1/statement");
        mockUpstream.createContext("/v1/statement", ex -> {
            String sql = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            executedSqls.add(sql);
            if (sql.startsWith("EXPLAIN (TYPE VALIDATE) ") && sql.contains("('")) {
                reply(ex, 200, """
                        {"id":"q-mismatch","error":{"errorName":"TYPE_MISMATCH","errorType":"USER_ERROR",
                        "message":"Insert query has mismatched column types: Table: [bigint], Query: [varchar]"}}
                        """);
                return;
            }
            reply(ex, 200, WorkspaceJson.write(Map.of("id", "q-" + executedSqls.size(),
                    "columns", List.of(Map.of("name", "Valid", "type", "boolean")),
                    "data", List.of(List.of(true)), "stats", Map.of("state", "FINISHED"))));
        });

        // The UI infers VARCHAR across the entire upload when the final row is text.
        // A nullable BIGINT target accepts a batch of NULLs but rejects the next batch.
        var rows = new java.util.ArrayList<>(java.util.Collections.nCopies(200, List.of("")));
        rows.add(List.of("invalid"));
        HttpResponse<String> mismatch = executeOverwrite("VARCHAR", rows);
        assertEquals(422, mismatch.statusCode(), mismatch.body());
        assertEquals("INGESTION_EXECUTION_FAILED", WorkspaceJson.tryParse(mismatch.body()).path("code").asText());
        String prefix = "EXPLAIN (TYPE VALIDATE) ";
        assertEquals(2, executedSqls.size());
        assertTrue(executedSqls.stream().allMatch(s -> s.startsWith(prefix + "INSERT INTO lake.sales.dim_channel")));
        assertTrue(executedSqls.getLast().contains("('invalid')"));

        executedSqls.clear();
        HttpResponse<String> ok = executeOverwrite("BIGINT", java.util.Collections.nCopies(201, List.of("42")));
        assertEquals(200, ok.statusCode(), ok.body());
        assertEquals(201, WorkspaceJson.tryParse(ok.body()).at("/result/writtenRows").asInt());
        assertEquals(5, executedSqls.size());
        assertEquals(prefix + executedSqls.get(3), executedSqls.get(0));
        assertEquals(prefix + executedSqls.get(4), executedSqls.get(1));
        assertEquals("TRUNCATE TABLE lake.sales.dim_channel", executedSqls.get(2));
    }

    @Test
    void overwriteRequiresExplicitTrinoValidationAndBoundsSparkSql()
            throws Exception
    {
        // The default stub responds with FINISHED and a number, not a validation boolean.
        HttpResponse<String> unconfirmed = executeOverwrite("BIGINT", List.of(List.of("42")));
        assertEquals(422, unconfirmed.statusCode(), unconfirmed.body());
        assertEquals("INGESTION_VALIDATION_FAILED", WorkspaceJson.tryParse(unconfirmed.body()).path("code").asText());
        assertEquals(1, executedSqls.size());
        assertTrue(executedSqls.getFirst().startsWith("EXPLAIN (TYPE VALIDATE) INSERT INTO "));

        executedSqls.clear();
        // Each 200-row batch would fit separately. Spark must overwrite in one statement.
        var large = post("/ws/api/v1/approvals", aliceCookie, Map.of("kind", "DATA_INGESTION", "reason", "覆盖导入",
                "payload", Map.of("mode", "FILE_UPLOAD", "targetEngine", "SPARK", "targetCatalog", "spark_catalog",
                        "targetSchema", "sales", "targetTable", "dim_channel", "writeMode", "OVERWRITE",
                        "columns", List.of(Map.of("name", "label", "type", "VARCHAR")),
                        "rows", java.util.Collections.nCopies(400, List.of("x".repeat(1400))))));
        assertEquals(400, large.statusCode(), large.body());
        assertEquals("SQL_TOO_LONG", WorkspaceJson.tryParse(large.body()).path("code").asText());
        assertTrue(executedSqls.isEmpty());
    }

    private HttpResponse<String> executeOverwrite(String type, List<List<String>> rows)
            throws Exception
    {
        var submitted = post("/ws/api/v1/approvals", aliceCookie, Map.of("kind", "DATA_INGESTION", "reason", "覆盖导入",
                "payload", Map.of("mode", "FILE_UPLOAD", "targetEngine", "TRINO", "targetCid", "10",
                        "targetCatalog", "lake", "targetSchema", "sales", "targetTable", "dim_channel", "writeMode", "OVERWRITE",
                        "columns", List.of(Map.of("name", "id", "type", type)), "rows", rows)));
        assertEquals(201, submitted.statusCode(), submitted.body());
        String path = "/ws/api/v1/approvals/" + WorkspaceJson.tryParse(submitted.body()).path("id").asText();
        assertEquals(200, post(path + "/approve", leadCookie, Map.of("comment", "ok")).statusCode());
        return post(path + "/execute", aliceCookie, Map.of());
    }

    @Test
    void fileIngestionExportThresholdEtlReleaseAndOaCallbackWorkEndToEnd()
            throws Exception
    {
        // --- A. Real Small-File DATA_INGESTION ---
        HttpResponse<String> ingSub = post("/ws/api/v1/approvals", aliceCookie, Map.of(
                "kind", "DATA_INGESTION",
                "reason", "导入月度渠道维表",
                "payload", Map.of(
                        "mode", "FILE_UPLOAD",
                        "fileName", "channels.csv",
                        "targetEngine", "TRINO",
                        "targetCid", "10",
                        "targetCatalog", "lake",
                        "targetSchema", "sales",
                        "targetTable", "dim_channel",
                        "writeMode", "CREATE",
                        "columns", List.of(Map.of("name", "id", "type", "BIGINT"), Map.of("name", "name", "type", "VARCHAR")),
                        "rows", List.of(List.of("1", "线上"), List.of("2", "线下"), List.of("3", "O'Brien")))));
        assertEquals(201, ingSub.statusCode());
        String ingAprId = WorkspaceJson.tryParse(ingSub.body()).path("id").asText();

        // Approve via HMAC-signed Enterprise OA webhook callback!
        String cbBody = WorkspaceJson.write(Map.of(
                "approvalId", ingAprId, "externalOaId", "OA-2026-001", "decision", "APPROVE",
                "approverAccount", "oa-director", "comment", "OA 已批"));
        HttpResponse<String> badSig = postRaw("/ws/api/v1/approvals/oa-callback", cbBody, "sha256=deadbeef");
        assertEquals(401, badSig.statusCode());
        HttpResponse<String> goodSig = postRaw("/ws/api/v1/approvals/oa-callback", cbBody, "sha256=" + hmac(OA_SECRET, cbBody));
        assertEquals(200, goodSig.statusCode());
        assertEquals("APPROVED", WorkspaceJson.tryParse(goodSig.body()).path("status").asText());

        executedSqls.clear();
        HttpResponse<String> ingExec = post("/ws/api/v1/approvals/" + ingAprId + "/execute", aliceCookie, Map.of());
        assertEquals(200, ingExec.statusCode());
        assertEquals(3, WorkspaceJson.tryParse(ingExec.body()).path("result").path("writtenRows").asInt());
        assertTrue(executedSqls.stream().anyMatch(s -> s.startsWith("CREATE TABLE IF NOT EXISTS lake.sales.dim_channel")));
        assertTrue(executedSqls.stream().anyMatch(s -> s.contains("INSERT INTO lake.sales.dim_channel") && s.contains("'O''Brien'")));

        // --- B. Tiered DATA_EXPORT (3 rows > freeRowLimit=2) ---
        HttpResponse<String> stmtResp = post("/ws/api/v1/statements", aliceCookie,
                Map.of("cid", "10", "catalog", "lake", "schema", "sales", "sql", "SELECT id, val FROM lake.sales.export_rows", "readOnly", true));
        assertEquals(202, stmtResp.statusCode());
        String stmtId = WorkspaceJson.tryParse(stmtResp.body()).path("id").asText();
        // Wait briefly for virtual-thread completion
        for (int i = 0; i < 30; i++) {
            JsonNode st = WorkspaceJson.tryParse(get("/ws/api/v1/statements/" + stmtId, aliceCookie).body());
            if ("SUCCEEDED".equals(st.path("status").asText())) break;
            Thread.sleep(50);
        }
        HttpResponse<String> dlBlocked = get("/ws/api/v1/statements/" + stmtId + "/download?format=csv", aliceCookie);
        assertEquals(403, dlBlocked.statusCode());
        assertEquals("EXPORT_APPROVAL_REQUIRED", WorkspaceJson.tryParse(dlBlocked.body()).path("code").asText());

        var exportRequest = Map.of(
                "kind", "DATA_EXPORT",
                "reason", "季度复盘导出",
                "payload", Map.of("statementId", stmtId, "format", "csv"));
        var expired = post("/ws/api/v1/approvals", aliceCookie, exportRequest);
        assertEquals(201, expired.statusCode(), expired.body());
        String expiredId = WorkspaceJson.tryParse(expired.body()).get("id").asText();
        String ticket = "/ws/api/v1/approvals/" + expiredId;
        assertEquals(200, post(ticket + "/approve", leadCookie, Map.of()).statusCode());
        jdbi.useHandle(h -> h.execute("UPDATE ws_approval SET expires_at = statement_timestamp() WHERE id = ?", expiredId));
        var preview = post(ticket + "/execute", aliceCookie, Map.of());
        assertEquals(403, preview.statusCode(), preview.body());
        assertEquals("APPROVAL_EXPIRED", WorkspaceJson.tryParse(preview.body()).path("code").asText());
        assertFalse(preview.body().contains("downloadUrl"));
        var denied = get("/ws/api/v1/statements/" + stmtId + "/download?format=csv&approvalId=" + expiredId, aliceCookie);
        assertEquals(403, denied.statusCode(), denied.body());
        assertEquals("APPROVAL_EXPIRED", WorkspaceJson.tryParse(denied.body()).path("code").asText());

        HttpResponse<String> expSub = post("/ws/api/v1/approvals", aliceCookie, exportRequest);
        assertEquals(201, expSub.statusCode());
        String expAprId = WorkspaceJson.tryParse(expSub.body()).path("id").asText();
        assertEquals(200, post("/ws/api/v1/approvals/" + expAprId + "/approve", leadCookie, Map.of("comment", "允许导出")).statusCode());

        // Format mismatch tamper check (requested csv, try downloading json) -> 403 PAYLOAD_MISMATCH
        HttpResponse<String> dlTamper = get("/ws/api/v1/statements/" + stmtId + "/download?format=json&approvalId=" + expAprId, aliceCookie);
        assertEquals(403, dlTamper.statusCode());
        assertEquals("PAYLOAD_MISMATCH", WorkspaceJson.tryParse(dlTamper.body()).path("code").asText());

        // Valid ticket downloads CSV & consumes ticket
        HttpResponse<String> dlOk = get("/ws/api/v1/statements/" + stmtId + "/download?format=csv&approvalId=" + expAprId, aliceCookie);
        assertEquals(200, dlOk.statusCode());
        assertTrue(dlOk.body().contains("id,val"));
        HttpResponse<String> dlReuse = get("/ws/api/v1/statements/" + stmtId + "/download?format=csv&approvalId=" + expAprId, aliceCookie);
        assertEquals(409, dlReuse.statusCode());

        // --- C. ETL_RELEASE bound to Console-synced SERVICE_PRINCIPAL ---
        JsonNode principals = WorkspaceJson.tryParse(get("/ws/api/v1/principals?kind=SERVICE_PRINCIPAL", leadCookie).body()).path("principals");
        String spId = principals.get(0).path("id").asText();

        HttpResponse<String> jobResp = post("/ws/api/v1/jobs", aliceCookie, Map.of(
                "name", "每日订单汇总",
                "scheduleCron", "0 2 * * *",
                "tasks", List.of(Map.of("name", "t1", "engine", "TRINO", "cid", "10", "catalog", "lake",
                        "schema", "sales", "readOnly", false, "sql", "INSERT INTO lake.sales.orders_daily SELECT 1"))));
        assertEquals(201, jobResp.statusCode());
        String jobId = WorkspaceJson.tryParse(jobResp.body()).path("id").asText();

        // Direct run blocked until approved
        HttpResponse<String> runBlocked = post("/ws/api/v1/jobs/" + jobId + "/run", aliceCookie, Map.of());
        assertEquals(403, runBlocked.statusCode());
        assertEquals("ETL_APPROVAL_REQUIRED", WorkspaceJson.tryParse(runBlocked.body()).path("code").asText());

        // Submit ETL_RELEASE -> approve -> execute -> run succeeds with servicePrincipalClientId in Airflow conf
        HttpResponse<String> etlSub = post("/ws/api/v1/approvals", aliceCookie, Map.of(
                "kind", "ETL_RELEASE",
                "reason", "首次生产上线",
                "payload", Map.of("jobId", jobId, "servicePrincipalId", spId)));
        assertEquals(201, etlSub.statusCode());
        String etlAprId = WorkspaceJson.tryParse(etlSub.body()).path("id").asText();
        assertEquals(200, post("/ws/api/v1/approvals/" + etlAprId + "/approve", leadCookie, Map.of("comment", "准予上线")).statusCode());
        assertEquals(200, post("/ws/api/v1/approvals/" + etlAprId + "/execute", aliceCookie, Map.of()).statusCode());

        tableChecks.clear();
        HttpResponse<String> runOk = post("/ws/api/v1/jobs/" + jobId + "/run", aliceCookie, Map.of());
        assertEquals(200, runOk.statusCode());
        assertEquals("SUCCEEDED", WorkspaceJson.tryParse(runOk.body()).path("status").asText());
        assertTrue(tableChecks.isEmpty(), tableChecks::toString);
        assertFalse(airflowConfs.isEmpty());
        assertEquals("sa-sales-etl", airflowConfs.getLast().path("servicePrincipalClientId").asText());

        // Editing job SQL invalidates approval automatically
        assertEquals(200, put("/ws/api/v1/jobs/" + jobId, aliceCookie, Map.of(
                "tasks", List.of(Map.of("name", "t1", "engine", "TRINO", "cid", "10", "catalog", "lake",
                        "schema", "sales", "readOnly", false, "sql", "INSERT INTO lake.sales.orders_daily SELECT 2")))).statusCode());
        HttpResponse<String> runAfterEdit = post("/ws/api/v1/jobs/" + jobId + "/run", aliceCookie, Map.of());
        assertEquals(403, runAfterEdit.statusCode());
        assertEquals("ETL_APPROVAL_REQUIRED", WorkspaceJson.tryParse(runAfterEdit.body()).path("code").asText());
        assertNotNull(runAfterEdit.body());
    }

    @Test
    void releasedTemplateBindsEachBusinessDateWithoutRecheckingTheSubmitter() throws Exception
    {
        String source = "datalake.terminal_ops.fold_fingerprint";
        String template = "SELECT SUM(attempts) FROM " + source + " WHERE dt = DATE '${business_date}'";
        var created = post("/ws/api/v1/jobs", aliceCookie, Map.of(
                "name", "指纹尝试次数日报", "scheduleCron", "5 1 * * *", "timezone", "Asia/Shanghai",
                "tasks", List.of(Map.of("name", "日报", "engine", "TRINO", "readOnly", true, "cid", "10",
                        "sql", template, "businessDateOffsetDays", -1))));
        assertEquals(201, created.statusCode(), created.body());
        String jobId = WorkspaceJson.tryParse(created.body()).path("id").asText();
        String job = "/ws/api/v1/jobs/" + jobId;
        JsonNode approval = submitLocalReview(jobId);
        String review = "/ws/api/v1/approvals/" + approval.path("id").asText();
        assertEquals(List.of(new TableCheck("Bearer " + TOKEN_PREFIX + "alice",
                template.replace("${business_date}", "2000-01-01"))), tableChecks);
        var snapshot = reviewResponse(get(review + "/etl-review", aliceCookie), 200);
        assertTrue(snapshot.path("definitionMatches").asBoolean());
        assertEquals(template, snapshot.at("/tasks/0/sql").asText());
        assertEquals(-1, snapshot.at("/tasks/0/businessDateOffsetDays").asInt());
        assertEquals(200, post(review + "/approve", leadCookie, Map.of("comment", "同意按业务日执行")).statusCode());
        var activated = post(review + "/execute", aliceCookie, Map.of());
        assertEquals(200, activated.statusCode(), activated.body());
        assertEquals("EXECUTED", WorkspaceJson.tryParse(activated.body()).path("status").asText());

        tableChecks.clear();
        denyTableAccess = true;
        var injected = post(job + "/run", aliceCookie, Map.of("businessDate", "2024-02-29' OR TRUE --"));
        assertEquals(400, injected.statusCode(), injected.body());
        assertTrue(airflowConfs.isEmpty());
        for (String day : List.of("2024-02-29", "2024-03-01")) {
            var response = post(job + "/run", aliceCookie, Map.of("businessDate", day));
            assertEquals(200, response.statusCode(), response.body());
            var run = WorkspaceJson.tryParse(response.body());
            assertEquals("SUCCEEDED", run.path("status").asText(), run::toString);
            assertEquals(day, run.at("/taskResults/0/businessDate").asText());
            var conf = airflowConfs.getLast();
            assertEquals(day, conf.path("businessDate").asText());
            assertEquals(template.replace("${business_date}", day), conf.at("/tasks/0/sql").asText());
            assertEquals(approval.path("payloadSha256"), conf.path("payloadSha256"));
            assertEquals(approval.path("id"), conf.path("approvalId"));
            assertEquals("sa-sales-etl", conf.path("servicePrincipalClientId").asText());
            assertFalse(conf.has("bearerToken"));
            assertFalse(conf.has("sessionCookie"));
        }
        var zone = ZoneId.of("Asia/Shanghai");
        var earliest = LocalDate.now(zone).minusDays(1);
        var automatic = post(job + "/run", aliceCookie, Map.of());
        var latest = LocalDate.now(zone).minusDays(1);
        assertEquals(200, automatic.statusCode(), automatic.body());
        String autoDate = WorkspaceJson.tryParse(automatic.body()).at("/taskResults/0/businessDate").asText();
        assertTrue(List.of(earliest.toString(), latest.toString()).contains(autoDate), autoDate);
        assertEquals(template.replace("${business_date}", autoDate), airflowConfs.getLast().at("/tasks/0/sql").asText());
        assertEquals(3, airflowConfs.size());
        assertTrue(tableChecks.isEmpty(), tableChecks::toString);
        JsonNode saved = WorkspaceJson.tryParse(get(job, aliceCookie).body());
        assertEquals(template, saved.at("/tasks/0/sql").asText());
        assertEquals(-1, saved.at("/tasks/0/businessDateOffsetDays").asInt());
        assertEquals(approval.path("payloadSha256"), saved.path("approvedPayloadSha256"));
    }

    @Test
    void sandboxRunsCheckPersonalTableAccessBeforeEachAirflowSubmission()
            throws Exception
    {
        String sql = "INSERT INTO lake.sandbox_alice.daily SELECT * FROM lake.sales.orders";
        HttpResponse<String> job = post("/ws/api/v1/jobs", aliceCookie, Map.of(
                "name", "订单试跑",
                "tasks", List.of(Map.of("name", "trial", "engine", "TRINO", "cid", "10", "catalog", "lake",
                        "schema", "sandbox_alice", "readOnly", false, "sql", sql))));
        assertEquals(201, job.statusCode(), job.body());
        String path = "/ws/api/v1/jobs/" + WorkspaceJson.tryParse(job.body()).path("id").asText() + "/run";
        TableCheck check = new TableCheck("Bearer " + TOKEN_PREFIX + "alice", sql);
        HttpResponse<String> trial = post(path, aliceCookie, Map.of());
        assertEquals(200, trial.statusCode(), trial.body());
        assertEquals(List.of(check), tableChecks);
        assertEquals(1, airflowConfs.size());

        denyTableAccess = true;
        HttpResponse<String> denied = post(path, aliceCookie, Map.of());
        assertEquals(403, denied.statusCode(), denied.body());
        assertEquals("TABLE_DENIED", WorkspaceJson.tryParse(denied.body()).path("code").asText());
        assertEquals(List.of(check, check), tableChecks);
        assertEquals(1, airflowConfs.size());
    }

    @Test
    void prepCompilationAcknowledgesPurposeAndPreviewExecutesOnlyBoundedSql() throws Exception
    {
        String base = "/ws/api/v1/prep-flows";
        var flow = WorkspaceJson.MAPPER.createObjectNode().put("sourceCid", "10").put("sourceEngine", "TRINO")
                .put("sourceCatalog", "datalake").put("sourceSchema", "device").put("sourceTable", "activation");
        flow.putArray("steps").addObject().put("type", "LIMIT").put("limit", 1000);
        var legacy = post(base + "/compile", aliceCookie, flow);
        assertEquals(200, legacy.statusCode(), legacy.body());
        var preview = WorkspaceJson.tryParse(legacy.body());
        assertEquals("PREVIEW", preview.path("purpose").asText());
        assertTrue(preview.path("compiledSql").asText().endsWith("LIMIT 200"));
        assertEquals(400, post(base + "/compile", aliceCookie, flow.put("purpose", "UNKNOWN")).statusCode());
        assertEquals(400, post(base + "/compile", aliceCookie, flow.putNull("purpose")).statusCode());
        var formal = post(base + "/compile", aliceCookie, flow.put("purpose", "JOB"));
        assertEquals(200, formal.statusCode(), formal.body());
        var job = WorkspaceJson.tryParse(formal.body());
        assertEquals("JOB", job.path("purpose").asText());
        assertTrue(job.path("qualityChecks").isEmpty());
        assertTrue(job.path("compiledSql").asText().contains("LIMIT 1000"));
        assertEquals(job.path("compiledSql").asText() + "\nLIMIT 200", preview.path("compiledSql").asText());
        assertTrue(tableChecks.isEmpty());
        assertTrue(executedSqls.isEmpty());

        // Even a caller passing the job purpose and arbitrary SQL cannot expand the preview.
        flow.put("compiledSql", "SELECT 999");
        var run = post(base + "/preview", aliceCookie, flow);
        assertEquals(200, run.statusCode(), run.body());
        String sql = preview.path("compiledSql").asText();
        assertEquals(sql, WorkspaceJson.tryParse(run.body()).path("compiledSql").asText());
        assertEquals(List.of(new TableCheck("Bearer " + TOKEN_PREFIX + "alice", sql)), tableChecks);
        assertEquals(List.of(sql), executedSqls);
        denyTableAccess = true;
        assertEquals(403, post(base + "/preview", aliceCookie, flow).statusCode());
        assertEquals(1, executedSqls.size());
    }

    @Test
    void prepQualityChecksRunOnTheirOwnInputBeforeTheBoundedPreview() throws Exception
    {
        String base = "/ws/api/v1/prep-flows";
        var steps = List.of(
                Map.of("type", "QUALITY", "ruleKey", "present", "action", "KEEP", "column", "successes", "op", "NOT_NULL"),
                Map.of("type", "QUALITY", "ruleKey", "valid_counts", "action", "DROP", "column", "successes",
                        "op", "<=", "otherColumn", "attempts"),
                Map.of("type", "QUALITY", "ruleKey", "positive", "action", "DROP", "column", "attempts", "op", ">", "value", "0"),
                Map.of("type", "AGGREGATE", "metrics", List.of(
                        Map.of("func", "SUM", "column", "attempts", "alias", "denominator"),
                        Map.of("func", "SUM", "column", "successes", "alias", "numerator"))));
        var flow = qualityFlow(steps);
        var formal = post(base + "/compile", aliceCookie, flow);
        assertEquals(200, formal.statusCode(), formal.body());
        var job = WorkspaceJson.tryParse(formal.body());
        var checks = job.path("qualityChecks");
        assertEquals("JOB", job.path("purpose").asText());
        assertEquals(3, checks.size(), job::toString);
        var pages = new LinkedHashMap<String, List<Long>>();
        for (int i = 0; i < checks.size(); i++) {
            var check = checks.get(i);
            assertEquals(steps.get(i).get("ruleKey"), check.path("ruleKey").asText());
            assertEquals(steps.get(i).get("action"), check.path("action").asText());
            String sql = check.path("sql").asText();
            assertFalse(sql.contains("LIMIT 200"), sql);
            pages.put(sql, prepSampleCounts(sql));
        }
        String previewSql = job.path("compiledSql").asText() + "\nLIMIT 200";
        pages.put(previewSql, prepSampleCounts(previewSql));
        // KEEP observes but retains the missing numerator. DROP removes both NULL and false comparisons.
        assertEquals(List.of(List.of(5L, 1L), List.of(5L, 3L), List.of(2L, 1L), List.of(10L, 9L)), List.copyOf(pages.values()));

        flow.put("compiledSql", "SELECT 999");
        flow.put("qualityChecks", List.of(Map.of("ruleKey", "forged", "sql", "SELECT 999")));
        var saved = post(base, aliceCookie, flow);
        assertEquals(201, saved.statusCode(), saved.body());
        String path = base + "/" + WorkspaceJson.tryParse(saved.body()).path("id").asText();
        var stored = WorkspaceJson.tryParse(get(path, aliceCookie).body());
        assertEquals(WorkspaceJson.MAPPER.valueToTree(steps), stored.path("steps"));
        assertEquals(previewSql, stored.path("compiledSql").asText());
        assertTrue(tableChecks.isEmpty());
        assertTrue(executedSqls.isEmpty());

        // Only serve the four SQL statements actually compiled and evaluated above.
        mockUpstream.removeContext("/v1/statement");
        mockUpstream.createContext("/v1/statement", ex -> {
            String sql = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            executedSqls.add(sql);
            if (!pages.containsKey(sql)) {
                reply(ex, 400, "{}");
                return;
            }
            boolean preview = previewSql.equals(sql);
            reply(ex, 200, WorkspaceJson.write(Map.of("id", "quality-" + executedSqls.size(),
                    "columns", List.of(Map.of("name", preview ? "denominator" : "checked_rows", "type", "bigint"),
                            Map.of("name", preview ? "numerator" : "failed_rows", "type", "bigint")),
                    "data", List.of(pages.get(sql)), "stats", Map.of("state", "FINISHED"))));
        });
        var run = post(base + "/preview", aliceCookie, flow);
        assertEquals(200, run.statusCode(), run.body());
        var response = WorkspaceJson.tryParse(run.body());
        assertEquals(previewSql, response.path("compiledSql").asText());
        assertEquals("SUCCEEDED", response.at("/execution/status").asText());
        assertEquals(10, response.at("/execution/rows/0/0").asInt());
        assertEquals(9, response.at("/execution/rows/0/1").asInt());
        assertEquals(3, response.path("qualityResults").size());
        for (int i = 0; i < checks.size(); i++) {
            var receipt = response.path("qualityResults").get(i);
            assertEquals(checks.get(i).path("ruleKey"), receipt.path("ruleKey"));
            assertEquals(checks.get(i).path("action"), receipt.path("action"));
            var counts = pages.get(checks.get(i).path("sql").asText());
            assertEquals(counts.getFirst().toString(), receipt.path("checkedRows").textValue());
            assertEquals(counts.getLast().toString(), receipt.path("failedRows").textValue());
        }
        assertEquals(List.copyOf(pages.keySet()), executedSqls);
        assertEquals(executedSqls.stream().map(sql -> new TableCheck("Bearer " + TOKEN_PREFIX + "alice", sql)).toList(), tableChecks);
        denyTableAccess = true;
        assertEquals(403, post(base + "/preview", aliceCookie, flow).statusCode());
        assertEquals(4, executedSqls.size());
    }

    private static Map<String, Object> qualityFlow(List<?> steps)
    {
        return new LinkedHashMap<>(Map.of("name", "指纹质量", "sourceCid", "10", "sourceEngine", "TRINO",
                "sourceCatalog", "datalake", "sourceSchema", "terminal_ops", "sourceTable", "fold_fingerprint",
                "steps", steps, "purpose", "JOB"));
    }

    private List<Long> prepSampleCounts(String sql)
    {
        // Execute the portable KEEP/DROP queries on the isolated test PostgreSQL database. No lake writes.
        String table = "datalake.terminal_ops.fold_fingerprint";
        assertTrue(sql.contains(table), sql);
        String sample = "(VALUES (10,9), (2,3), (0,0), (NULL,1), (1,NULL)) AS sample(attempts,successes)";
        return jdbi.withHandle(h -> h.createQuery(sql.replace(table, sample))
                .map((rs, ctx) -> List.of(rs.getLong(1), rs.getLong(2))).one());
    }

    @Test
    void prepQualityCannotContinueAfterMalformedCountersOrAnEngineFailure() throws Exception
    {
        String base = "/ws/api/v1/prep-flows";
        var flow = qualityFlow(List.of(Map.of("type", "QUALITY", "ruleKey", "valid_counts", "action", "FAIL",
                "column", "successes", "op", "<=", "otherColumn", "attempts")));
        var formal = post(base + "/compile", aliceCookie, flow);
        assertEquals(200, formal.statusCode(), formal.body());
        var job = WorkspaceJson.tryParse(formal.body());
        String check = job.at("/qualityChecks/0/sql").asText();
        assertEquals("FAIL", job.at("/qualityChecks/0/action").asText());
        assertTrue(check.contains("UQP_QUALITY_valid_counts_"));
        assertTrue(job.path("compiledSql").asText().contains("UQP_QUALITY_valid_counts_"));
        // The regular fixture returns HTTP 200 but only one column, not the required quality counts.
        var malformed = post(base + "/preview", aliceCookie, flow);
        assertEquals(422, malformed.statusCode(), malformed.body());
        assertEquals("PREP_QUALITY_INVALID", WorkspaceJson.tryParse(malformed.body()).path("code").asText());
        assertEquals(List.of(check), executedSqls);

        mockUpstream.removeContext("/v1/statement");
        mockUpstream.createContext("/v1/statement", ex -> {
            executedSqls.add(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(ex, 200, """
                    {"id":"q-failed","error":{"errorName":"INVALID_CAST_ARGUMENT",
                    "message":"Cannot cast UQP_QUALITY_valid_counts_3 to BIGINT. private-engine-detail"}}
                    """);
        });
        var failed = post(base + "/preview", aliceCookie, flow);
        assertEquals(422, failed.statusCode(), failed.body());
        assertEquals("PREP_QUALITY_FAILED", WorkspaceJson.tryParse(failed.body()).path("code").asText());
        assertFalse(failed.body().contains("private-engine-detail"));
        assertEquals(List.of(check, check), executedSqls);
        flow.put("sourceEngine", "SPARK");
        var spark = post(base + "/compile", aliceCookie, flow);
        assertEquals(200, spark.statusCode(), spark.body());
        var sparkJob = WorkspaceJson.tryParse(spark.body());
        assertTrue(sparkJob.at("/qualityChecks/0/sql").asText().contains("raise_error("));
        assertTrue(sparkJob.path("compiledSql").asText().contains("raise_error("));
    }

    @Test
    void prepQualityRejectsInvalidRulesBeforeSavingOrExecuting() throws Exception
    {
        String base = "/ws/api/v1/prep-flows";
        var rule = WorkspaceJson.MAPPER.createObjectNode().put("type", "QUALITY").put("ruleKey", "valid_counts")
                .put("column", "successes").put("action", "DROP").put("op", "<=").put("otherColumn", "attempts");
        for (var invalid : List.of(rule.deepCopy().put("ruleKey", "9bad"),
                rule.deepCopy().put("ruleKey", "x".repeat(41)), rule.deepCopy().put("action", "IGNORE"),
                rule.deepCopy().put("column", "successes OR true"), rule.deepCopy().put("otherColumn", "attempts; DELETE"),
                rule.deepCopy().put("op", "LIKE"), rule.deepCopy().put("op", "NOT_NULL"),
                rule.deepCopy().put("value", "1"), rule.deepCopy().without("otherColumn"),
                rule.deepCopy().put("value", "0 OR TRUE").without("otherColumn"))) {
            assertEquals(400, post(base + "/compile", aliceCookie, qualityFlow(List.of(invalid))).statusCode(), invalid::toString);
        }
        var duplicate = qualityFlow(List.of(rule, rule));
        assertEquals(400, post(base + "/compile", aliceCookie, duplicate).statusCode());
        assertEquals(400, post(base + "/preview", aliceCookie, duplicate).statusCode());
        assertEquals(400, post(base, aliceCookie, duplicate).statusCode());
        duplicate.remove("sourceCid");
        assertEquals(400, post(base, aliceCookie, duplicate).statusCode());
        var rules = new java.util.ArrayList<JsonNode>();
        for (int i = 0; i < 8; i++) rules.add(rule.deepCopy().put("ruleKey", "valid_" + i));
        var saved = post(base, aliceCookie, qualityFlow(rules));
        assertEquals(201, saved.statusCode(), saved.body());
        String path = base + "/" + WorkspaceJson.tryParse(saved.body()).path("id").asText();
        rules.add(rule);
        assertEquals(400, put(path, aliceCookie, Map.of("steps", rules)).statusCode());
        assertEquals(8, WorkspaceJson.tryParse(get(path, aliceCookie).body()).path("steps").size());
        assertTrue(tableChecks.isEmpty());
        assertTrue(executedSqls.isEmpty());
    }

    @Test
    void prepFlowResponsesReportOwnerEditorAndViewerRights() throws Exception
    {
        String base = "/ws/api/v1/prep-flows";
        var created = post(base, aliceCookie, Map.of("name", "维测流程"));
        assertEquals(201, created.statusCode(), created.body());
        var owner = WorkspaceJson.tryParse(created.body());
        assertPrepRights(owner, true, true);
        String id = owner.get("id").asText();
        String path = base + "/" + id;
        var updated = put(path, aliceCookie, Map.of("name", "更新后"));
        assertEquals(200, updated.statusCode(), updated.body());
        assertPrepRights(WorkspaceJson.tryParse(updated.body()), true, true);
        String runner = loginCookie("runner");
        assertPrepRights(WorkspaceJson.tryParse(get(base, runner).body()).at("/flows/0"), false, false);
        assertPrepRights(WorkspaceJson.tryParse(get(path, runner).body()), false, false);
        assertEquals(403, put(path, runner, Map.of("name", "未授权")).statusCode());
        var shared = put("/ws/api/v1/acl/prep_flow/" + id, aliceCookie, Map.of("entries",
                List.of(Map.of("granteeKind", "USER", "granteeId", "runner", "permission", "EDITOR"))));
        assertEquals(200, shared.statusCode(), shared.body());
        var edited = put(path, runner, Map.of("name", "授权编辑"));
        assertEquals(200, edited.statusCode(), edited.body());
        assertPrepRights(WorkspaceJson.tryParse(edited.body()), true, false);
        assertPrepRights(WorkspaceJson.tryParse(get(base, runner).body()).at("/flows/0"), true, false);
    }

    private static void assertPrepRights(JsonNode flow, boolean canEdit, boolean canDelete)
    {
        assertEquals(WorkspaceJson.MAPPER.valueToTree(canEdit), flow.get("canEdit"));
        assertEquals(WorkspaceJson.MAPPER.valueToTree(canDelete), flow.get("canDelete"));
    }

    @Test
    void prepPatchesRecompileAgainstTheCurrentSourceAndClearStaleSql() throws Exception
    {
        String base = "/ws/api/v1/prep-flows";
        var created = post(base, aliceCookie, Map.of("name", "维测分析", "sourceCid", "10", "sourceEngine", "TRINO",
                "sourceCatalog", "datalake", "sourceSchema", "device", "sourceTable", "activation",
                "steps", List.of(Map.of("type", "LIMIT", "limit", 20))));
        assertEquals(201, created.statusCode(), created.body());
        String path = base + "/" + WorkspaceJson.tryParse(created.body()).get("id").asText();
        var moved = put(path, aliceCookie, Map.of("sourceSchema", "release", "compiledSql", "SELECT 999"));
        assertEquals(200, moved.statusCode(), moved.body());
        String sql = WorkspaceJson.tryParse(moved.body()).get("compiledSql").asText();
        assertTrue(sql.contains("FROM datalake.release.activation"), sql);
        assertTrue(sql.contains("LIMIT 20\n") && sql.endsWith("LIMIT 200"), sql);
        var recataloged = put(path, aliceCookie, Map.of("sourceCatalog", "archive"));
        assertTrue(WorkspaceJson.tryParse(recataloged.body()).get("compiledSql").asText().contains("FROM archive.release.activation"));
        assertEquals(400, put(path, aliceCookie, Map.of("steps", "broken")).statusCode());
        var cleared = put(path, aliceCookie, Map.of("steps", List.of()));
        assertEquals("SELECT *\nFROM archive.release.activation\nLIMIT 200",
                WorkspaceJson.tryParse(cleared.body()).get("compiledSql").asText());
        assertEquals(403, put(path, loginCookie("runner"), Map.of("sourceTable", "other")).statusCode());
        var empty = put(path, aliceCookie, Map.of("sourceTable", ""));
        assertEquals("", WorkspaceJson.tryParse(empty.body()).get("compiledSql").asText());
        assertEquals("", WorkspaceJson.tryParse(get(path, aliceCookie).body()).get("compiledSql").asText());
        assertTrue(executedSqls.isEmpty());
    }

    @Test
    void pausedQueryScheduleCannotPublishAndReviewLocksOnlyItsOwnTrigger() throws Exception
    {
        String sp = WorkspaceJson.tryParse(get("/ws/api/v1/principals?kind=SERVICE_PRINCIPAL", leadCookie).body())
                .at("/principals/0/id").asText();
        JsonNode query = WorkspaceJson.tryParse(post("/ws/api/v1/queries", aliceCookie, Map.of(
                "name", "激活量", "sql", "SELECT id FROM lake.sales.orders", "engine", "TRINO",
                "cid", "10", "catalog", "lake", "schema", "sales")).body());
        String path = "/ws/api/v1/queries/" + query.get("id").asText() + "/schedules";
        var created = post(path, aliceCookie, Map.of("name", "激活量日报", "scheduleCron", "0 0 * * *", "timezone", "Asia/Shanghai",
                "enabled", false, "expectedQueryUpdatedAt", query.get("updatedAt").asText()));
        assertEquals(201, created.statusCode(), created.body());
        var paused = WorkspaceJson.tryParse(created.body());
        String id = paused.get("id").asText();
        var release = Map.of("kind", "ETL_RELEASE", "reason", "生产发布",
                "payload", Map.of("jobId", id, "servicePrincipalId", sp));
        var blocked = post("/ws/api/v1/approvals", aliceCookie, release);
        assertEquals(409, blocked.statusCode(), blocked.body());
        assertEquals("SCHEDULE_PAUSED", WorkspaceJson.tryParse(blocked.body()).path("code").asText());
        assertTrue(tableChecks.isEmpty());
        var enabled = put(path + "/" + id, aliceCookie, Map.of("name", "激活量日报", "scheduleCron", "0 0 * * *",
                "timezone", "Asia/Shanghai", "enabled", true, "expectedUpdatedAt", paused.get("updatedAt").asText()));
        assertEquals(200, enabled.statusCode(), enabled.body());
        var pending = post("/ws/api/v1/approvals", aliceCookie, release);
        assertEquals(201, pending.statusCode(), pending.body());
        var removal = Map.of("name", "激活量日报", "scheduleCron", "", "timezone", "Asia/Shanghai", "enabled", false,
                "expectedUpdatedAt", WorkspaceJson.tryParse(enabled.body()).get("updatedAt").asText());
        String approval = "/ws/api/v1/approvals/" + WorkspaceJson.tryParse(pending.body()).get("id").asText();
        for (String state : List.of("PENDING", "APPROVED", "EXECUTED")) {
            if (state.equals("APPROVED")) {
                assertEquals(200, post(approval + "/approve", leadCookie, Map.of("comment", "准予上线")).statusCode());
            }
            if (state.equals("EXECUTED")) {
                assertEquals(200, post(approval + "/execute", aliceCookie, Map.of()).statusCode());
            }
            assertTrue(WorkspaceJson.tryParse(get(path, aliceCookie).body()).at("/jobs/0/scheduleLocked").asBoolean(), state);
            var locked = put(path + "/" + id, aliceCookie, removal);
            assertEquals(409, locked.statusCode(), locked.body());
            assertEquals("SCHEDULE_LOCKED", WorkspaceJson.tryParse(locked.body()).path("code").asText());
        }

        // An ordinary AresClaw draft can be disabled before its first release.
        var draft = post("/ws/api/v1/jobs", aliceCookie, Map.of("name", "AresClaw 草案", "enabled", false,
                "scheduleCron", "@daily", "tasks", List.of(Map.of("queryId", query.get("id").asText(), "readOnly", true))));
        String draftId = WorkspaceJson.tryParse(draft.body()).get("id").asText();
        var submitted = post("/ws/api/v1/approvals", aliceCookie, Map.of("kind", "ETL_RELEASE", "reason", "提审",
                "payload", Map.of("jobId", draftId, "servicePrincipalId", sp)));
        assertEquals(201, submitted.statusCode(), submitted.body());
        assertTrue(airflowConfs.isEmpty());
    }

    @Test
    void expiredReleaseUnlocksScheduleBeforeClaimAndCommitsExpiryBeforeReturningForbidden() throws Exception
    {
        var query = WorkspaceJson.tryParse(post("/ws/api/v1/queries", aliceCookie, Map.of(
                "name", "日报", "sql", "SELECT id FROM lake.sales.orders", "engine", "TRINO",
                "cid", "10", "catalog", "lake", "schema", "sales")).body());
        String schedules = "/ws/api/v1/queries/" + query.get("id").asText() + "/schedules";
        var created = post(schedules, aliceCookie, Map.of("name", "日报", "scheduleCron", "0 0 * * *",
                "timezone", "Asia/Shanghai", "enabled", true, "expectedQueryUpdatedAt", query.get("updatedAt").asText()));
        assertEquals(201, created.statusCode(), created.body());
        var job = WorkspaceJson.tryParse(created.body());
        String jobId = job.get("id").asText();
        String id = submitLocalReview(jobId).get("id").asText();
        String approvals = "/ws/api/v1/approvals";
        String ticket = approvals + "/" + id;
        assertEquals(200, post(ticket + "/approve", leadCookie, Map.of()).statusCode());
        assertTrue(WorkspaceJson.tryParse(get(schedules, aliceCookie).body()).at("/jobs/0/scheduleLocked").asBoolean());
        jdbi.useHandle(h -> h.execute("UPDATE ws_approval SET expires_at = statement_timestamp() WHERE id = ?", id));

        assertEquals("EXPIRED", WorkspaceJson.tryParse(get(ticket, aliceCookie).body()).path("status").asText());
        var expired = get(approvals + "?scope=mine&status=EXPIRED", aliceCookie);
        assertEquals(id, WorkspaceJson.tryParse(expired.body()).at("/approvals/0/id").asText());
        assertEquals("EXPIRED", WorkspaceJson.tryParse(expired.body()).at("/approvals/0/status").asText());
        assertTrue(WorkspaceJson.tryParse(get(approvals + "?scope=mine&status=APPROVED", aliceCookie).body())
                .get("approvals").isEmpty());
        assertFalse(WorkspaceJson.tryParse(get(schedules, aliceCookie).body()).at("/jobs/0/scheduleLocked").asBoolean(true));
        var changed = put(schedules + "/" + jobId, aliceCookie, Map.of("name", "日报", "scheduleCron", "0 1 * * *",
                "timezone", "Asia/Shanghai", "enabled", true, "expectedUpdatedAt", job.get("updatedAt").asText()));
        assertEquals(200, changed.statusCode(), changed.body());
        assertEquals(404, post(ticket + "/execute", otherTenantCookie, Map.of()).statusCode());
        assertEquals(403, post(ticket + "/execute", loginCookie("runner"), Map.of()).statusCode());
        assertEquals("APPROVED", jdbi.withHandle(h -> h.createQuery("SELECT status FROM ws_approval WHERE id=:id")
                .bind("id", id).mapTo(String.class).one()));

        for (int attempt = 0; attempt < 2; attempt++) {
            var rejected = post(ticket + "/execute", aliceCookie, Map.of());
            assertEquals(403, rejected.statusCode(), rejected.body());
            assertEquals("APPROVAL_EXPIRED", WorkspaceJson.tryParse(rejected.body()).path("code").asText());
            assertEquals("EXPIRED", jdbi.withHandle(h -> h.createQuery(
                    "SELECT status FROM ws_approval WHERE id=:id AND executed_at IS NULL AND result_json IS NULL")
                    .bind("id", id).mapTo(String.class).one()));
        }
        assertFalse(WorkspaceJson.tryParse(get("/ws/api/v1/jobs/" + jobId, aliceCookie).body()).hasNonNull("approvedApprovalId"));
        assertTrue(airflowConfs.isEmpty());
        assertTrue(executedSqls.isEmpty());
    }

    @Test
    void approvedAirflowReleaseKeepsCheckedQuerySnapshotWhenPersonalTableAccessIsRevoked()
            throws Exception
    {
        String sql = "INSERT INTO lake.sales.orders_daily SELECT id FROM lake.sales.orders";
        String changedSql = "INSERT INTO lake.sales.orders_daily SELECT id FROM lake.sales.other_orders";
        HttpResponse<String> query = post("/ws/api/v1/queries", aliceCookie, Map.of(
                "name", "订单来源", "sql", sql, "engine", "TRINO", "cid", "10", "catalog", "lake", "schema", "sales"));
        assertEquals(201, query.statusCode(), query.body());
        String queryId = WorkspaceJson.tryParse(query.body()).path("id").asText();
        String queryPath = "/ws/api/v1/queries/" + queryId;
        HttpResponse<String> job = post("/ws/api/v1/jobs", aliceCookie, Map.of(
                "name", "每日订单快照", "scheduleCron", "0 2 * * *",
                "tasks", List.of(Map.of("name", "load", "queryId", queryId, "readOnly", false))));
        assertEquals(201, job.statusCode(), job.body());
        String jobId = WorkspaceJson.tryParse(job.body()).path("id").asText();
        String runPath = "/ws/api/v1/jobs/" + jobId + "/run";
        String spId = WorkspaceJson.tryParse(get("/ws/api/v1/principals?kind=SERVICE_PRINCIPAL", leadCookie).body())
                .at("/principals/0/id").asText();
        Map<String, Object> release = Map.of("kind", "ETL_RELEASE", "reason", "每日订单上线",
                "payload", Map.of("jobId", jobId, "servicePrincipalId", spId));

        // Reading the query and editing the job do not grant the right to release or run it.
        String runnerCookie = loginCookie("runner");
        assertEquals(200, put(queryPath + "/acl", aliceCookie, Map.of("entries", List.of(
                Map.of("granteeId", "runner", "permission", "VIEW")))).statusCode());
        String jobAcl = "/ws/api/v1/acl/job/" + jobId;
        assertEquals(200, put(jobAcl, aliceCookie, Map.of("entries", List.of(
                Map.of("granteeId", "runner", "permission", "EDITOR")))).statusCode());
        JsonNode editable = WorkspaceJson.tryParse(get("/ws/api/v1/jobs/" + jobId, runnerCookie).body());
        assertTrue(editable.path("canEdit").asBoolean());
        assertFalse(editable.path("canRun").asBoolean());
        HttpResponse<String> forbidden = post("/ws/api/v1/approvals", runnerCookie, release);
        assertEquals(403, forbidden.statusCode(), forbidden.body());
        assertTrue(tableChecks.isEmpty(), tableChecks::toString);

        HttpResponse<String> submitted = post("/ws/api/v1/approvals", aliceCookie, release);
        assertEquals(201, submitted.statusCode(), submitted.body());
        assertEquals(List.of(new TableCheck("Bearer " + TOKEN_PREFIX + "alice", sql)), tableChecks);
        JsonNode approval = WorkspaceJson.tryParse(submitted.body());
        String approvalId = approval.path("id").asText();
        String digest = approval.path("payloadSha256").asText();
        assertTrue(digest.matches("[0-9a-f]{64}"));
        HttpResponse<String> pending = get("/ws/api/v1/approvals?scope=pending", leadCookie);
        assertEquals(200, pending.statusCode(), pending.body());
        assertEquals(approvalId, WorkspaceJson.tryParse(pending.body()).at("/approvals/0/id").asText());
        assertFalse(pending.body().contains(sql));
        assertEquals(200, post("/ws/api/v1/approvals/" + approvalId + "/approve", leadCookie, Map.of("comment", "准予上线")).statusCode());
        HttpResponse<String> activated = post("/ws/api/v1/approvals/" + approvalId + "/execute", aliceCookie, Map.of());
        assertEquals(200, activated.statusCode(), activated.body());
        assertEquals("EXECUTED", WorkspaceJson.tryParse(activated.body()).path("status").asText());
        assertTrue(airflowConfs.isEmpty());

        tableChecks.clear();
        assertEquals(403, post(runPath, runnerCookie, Map.of()).statusCode());
        assertTrue(airflowConfs.isEmpty());
        HttpResponse<String> first = post(runPath, aliceCookie, Map.of());
        assertEquals(200, first.statusCode(), first.body());
        assertEquals(1, airflowConfs.size());
        assertTrue(tableChecks.isEmpty(), tableChecks::toString);

        assertEquals(200, put(queryPath, aliceCookie, Map.of("sql", changedSql)).statusCode());
        assertEquals(200, put(jobAcl, aliceCookie, Map.of("entries", List.of(
                Map.of("granteeId", "runner", "permission", "EDITOR", "actions", List.of("RUN"))))).statusCode());
        denyTableAccess = true;
        HttpResponse<String> retried = post(runPath, runnerCookie, Map.of());
        assertEquals(200, retried.statusCode(), retried.body());
        assertEquals("SUCCEEDED", WorkspaceJson.tryParse(retried.body()).path("status").asText());
        assertTrue(tableChecks.isEmpty(), tableChecks::toString);
        assertEquals(2, airflowConfs.size());
        assertEquals("runner", airflowConfs.getLast().path("account").asText());
        for (JsonNode conf : airflowConfs) {
            assertEquals(approvalId, conf.path("approvalId").asText());
            assertEquals(digest, conf.path("payloadSha256").asText());
            assertEquals(spId, conf.path("servicePrincipalId").asText());
            assertEquals("sa-sales-etl", conf.path("servicePrincipalClientId").asText());
            assertEquals(sql, conf.at("/tasks/0/sql").asText());
            assertEquals("10", conf.at("/tasks/0/cid").asText());
            assertFalse(conf.has("bearerToken"));
            assertFalse(conf.has("sessionCookie"));
            assertFalse(conf.toString().contains(TOKEN_PREFIX));
            assertFalse(conf.toString().contains(aliceCookie.split("=", 2)[1]));
            assertFalse(conf.toString().contains(runnerCookie.split("=", 2)[1]));
        }

        HttpResponse<String> next = post("/ws/api/v1/approvals", aliceCookie, release);
        assertEquals(403, next.statusCode(), next.body());
        assertEquals("TABLE_DENIED", WorkspaceJson.tryParse(next.body()).path("code").asText());
        assertEquals(List.of(new TableCheck("Bearer " + TOKEN_PREFIX + "alice", changedSql)), tableChecks);
        assertEquals(2, airflowConfs.size());
    }

    private static JsonNode reviewResponse(HttpResponse<String> response, int status, String... privateValues)
    {
        assertEquals(status, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("Cache-Control").orElse("").contains("no-store"));
        for (String value : privateValues) {
            assertFalse(response.body().contains(value), "Unexpected disclosure in " + response.uri().getPath());
        }
        return WorkspaceJson.tryParse(response.body());
    }

    private void assertEtlSummariesHideSql(String id, String sqlMarker)
            throws Exception
    {
        String base = "/ws/api/v1/approvals";
        for (String cookie : List.of(aliceCookie, leadCookie)) {
            String scope = cookie.equals(aliceCookie) ? "mine" : "pending";
            var list = reviewResponse(get(base + "?scope=" + scope, cookie), 200, sqlMarker);
            var detail = reviewResponse(get(base + "/" + id, cookie), 200, sqlMarker);
            assertEquals(id, list.at("/approvals/0/id").asText());
            assertEquals(id, detail.path("id").asText());
            for (JsonNode result : List.of(list, detail)) {
                assertTrue(result.findValues("sql").isEmpty());
                assertTrue(result.findValues("tasks").isEmpty());
                assertTrue(result.findValues("servicePrincipalClientId").isEmpty());
            }
        }
    }

    private JsonNode submitLocalReview(String jobId)
            throws Exception
    {
        var principals = get("/ws/api/v1/principals?kind=SERVICE_PRINCIPAL", leadCookie);
        String sp = WorkspaceJson.tryParse(principals.body()).at("/principals/0/id").asText();
        var response = post("/ws/api/v1/approvals", aliceCookie, Map.of(
                "kind", "ETL_RELEASE", "reason", "核对维测汇总任务",
                "payload", Map.of("jobId", jobId, "servicePrincipalId", sp)));
        assertEquals(201, response.statusCode(), response.body());
        var approval = WorkspaceJson.tryParse(response.body());
        assertTrue(approval.findValues("sql").isEmpty());
        return approval;
    }

    private String sharedReviewQuery(String owner, String sql)
            throws Exception
    {
        var created = post("/ws/api/v1/queries", owner, Map.of("name", "维测汇总", "cid", "10",
                "catalog", "datalake", "schema", "terminal_ops", "engine", "TRINO", "sql", sql));
        assertEquals(201, created.statusCode(), created.body());
        String id = WorkspaceJson.tryParse(created.body()).path("id").asText();
        assertEquals(200, put("/ws/api/v1/queries/" + id + "/acl", owner, Map.of(
                "entries", List.of(Map.of("granteeId", "alice", "permission", "VIEW")))).statusCode());
        return id;
    }

    @Test
    void etlReviewRequiresApprovalVisibilityJobEditingAndEveryReferencedQuery()
            throws Exception
    {
        String runner = loginCookie("runner");
        String firstSql = "SELECT model, COUNT(*) AS reviewed_count FROM datalake.terminal_ops.activation GROUP BY model";
        String secondSql = "SELECT SUM(attempts) AS reviewed_attempts FROM datalake.terminal_ops.fold_fingerprint";
        String first = sharedReviewQuery(runner, firstSql);
        String second = sharedReviewQuery(runner, secondSql);
        var job = post("/ws/api/v1/jobs", aliceCookie, Map.of(
                "name", "终端日报", "scheduleCron", "15 8 * * *", "timezone", "Asia/Shanghai",
                "maxRetries", 2, "timeoutSec", 180, "tasks", List.of(
                        Map.of("name", "汇总激活", "queryId", first, "readOnly", true,
                                "taskKey", "activation_rollup", "dependsOn", List.of("unlock_rollup")),
                        Map.of("name", "汇总解锁", "queryId", second, "readOnly", true,
                                "taskKey", "unlock_rollup", "dependsOn", List.of()))));
        assertEquals(201, job.statusCode(), job.body());
        String jobId = WorkspaceJson.tryParse(job.body()).path("id").asText();
        JsonNode approval = submitLocalReview(jobId);
        String id = approval.path("id").asText();
        String review = "/ws/api/v1/approvals/" + id + "/etl-review";
        String acl = "/ws/api/v1/acl/job/" + jobId;
        tableChecks.clear();
        assertEtlSummariesHideSql(id, "reviewed_");
        reviewResponse(get(review, otherTenantCookie), 404, "reviewed_", jobId, "unlock_rollup");
        // A tenant administrator can read the approval but has no automatic job access.
        reviewResponse(get(review, leadCookie), 404, "reviewed_", jobId);
        assertEquals(200, put(acl, aliceCookie, Map.of("entries", List.of(
                Map.of("granteeId", "runner", "permission", "EDITOR"),
                Map.of("granteeId", "lead", "permission", "VIEWER")))).statusCode());
        assertTrue(WorkspaceJson.tryParse(get("/ws/api/v1/jobs/" + jobId, runner).body()).path("canEdit").asBoolean());
        assertEquals("APPROVAL_FORBIDDEN", reviewResponse(get(review, runner), 403, "reviewed_", jobId).path("code").asText());
        assertEquals("JOB_FORBIDDEN", reviewResponse(get(review, leadCookie), 403, "reviewed_", jobId, "unlock_rollup").path("code").asText());

        // EDIT without RUN is sufficient for inspection. No personal table preflight is performed here.
        assertEquals(200, put(acl, aliceCookie, Map.of("entries", List.of(
                Map.of("granteeId", "lead", "permission", "EDITOR")))).statusCode());
        denyTableAccess = true;
        var matched = reviewResponse(get(review, leadCookie), 200, TOKEN_PREFIX, "servicePrincipalClientId");
        assertEquals(id, matched.path("approvalId").asText());
        assertEquals(jobId, matched.path("jobId").asText());
        assertEquals(approval.path("payloadSha256"), matched.path("payloadSha256"));
        assertTrue(matched.path("definitionSha256").asText().matches("[0-9a-f]{64}"));
        assertEquals(approval.at("/payload/servicePrincipalId"), matched.path("servicePrincipalId"));
        assertEquals("15 8 * * *", matched.path("scheduleCron").asText());
        assertEquals("Asia/Shanghai", matched.path("timezone").asText());
        assertEquals(2, matched.path("maxRetries").asInt());
        assertEquals(180, matched.path("timeoutSec").asInt());
        assertTrue(matched.path("definitionMatches").asBoolean());
        assertEquals(2, matched.path("tasks").size());
        assertEquals("MATCHED", matched.at("/tasks/0/status").asText());
        assertEquals("activation_rollup", matched.at("/tasks/0/taskKey").asText());
        assertEquals("unlock_rollup", matched.at("/tasks/0/dependsOn/0").asText());
        assertEquals("unlock_rollup", matched.at("/tasks/1/taskKey").asText());
        assertTrue(matched.at("/tasks/1/dependsOn").isArray());
        assertTrue(matched.at("/tasks/1/dependsOn").isEmpty());
        assertEquals(firstSql, matched.at("/tasks/0/sql").asText());
        assertEquals(secondSql, matched.at("/tasks/1/sql").asText());
        assertEquals(second, matched.at("/tasks/1/queryId").asText());
        assertEquals(2, matched.at("/tasks/1/index").asInt());
        assertEquals("datalake", matched.at("/tasks/1/catalog").asText());
        assertEquals("terminal_ops", matched.at("/tasks/1/schema").asText());
        assertTrue(matched.at("/tasks/1/readOnly").asBoolean());
        assertEquals(secondSql, reviewResponse(get(review, aliceCookie), 200).at("/tasks/1/sql").asText());

        String query = "/ws/api/v1/queries/" + second;
        String replacement = "SELECT SUM(successes) AS new_metric FROM datalake.terminal_ops.fold_fingerprint";
        assertEquals(200, put(query, runner, Map.of("sql", replacement)).statusCode());
        var changed = reviewResponse(get(review, aliceCookie), 200, "reviewed_attempts", "new_metric",
                "activation_rollup", "unlock_rollup", "taskKey", "dependsOn");
        assertFalse(changed.path("definitionMatches").asBoolean(true));
        assertEquals(firstSql, changed.at("/tasks/0/sql").asText());
        assertEquals("CHANGED", changed.at("/tasks/1/status").asText());
        assertFalse(changed.at("/tasks/1").has("sql"));

        assertEquals(200, put(query + "/acl", runner, Map.of("entries", List.of())).statusCode());
        var revoked = reviewResponse(get(review, aliceCookie), 403, "reviewed_", "new_metric", jobId);
        assertEquals("JOB_FORBIDDEN", revoked.path("code").asText());
        // The creator can repair the current draft. Removing a private reference from it must
        // not make the submitted snapshot (which still includes the private query) readable.
        var repaired = put("/ws/api/v1/jobs/" + jobId, aliceCookie, Map.of(
                "tasks", List.of(Map.of("name", "汇总激活", "queryId", first, "readOnly", true))));
        assertEquals(200, repaired.statusCode(), repaired.body());
        assertTrue(WorkspaceJson.tryParse(repaired.body()).path("canEdit").asBoolean());
        var hidden = reviewResponse(get(review, aliceCookie), 403, "reviewed_", "new_metric", jobId);
        assertEquals("JOB_FORBIDDEN", hidden.path("code").asText());
        assertTrue(tableChecks.isEmpty());
        assertTrue(executedSqls.isEmpty());
        assertTrue(airflowConfs.isEmpty());
    }

    @Test
    void etlReviewComparesGitSnapshotWithoutReturningReplacedOrRemovedSql()
            throws Exception
    {
        var upstream = new GitReleaseUpstream();
        enableGitReleases(upstream);
        String sql = "INSERT INTO lake.sales.daily SELECT original_metric FROM lake.sales.events";
        String jobId = createGitJob(sql);
        JsonNode approval = submitGitRelease(jobId, "sales", 201);
        String id = approval.path("id").asText();
        String review = "/ws/api/v1/approvals/" + id + "/etl-review";
        assertEtlSummariesHideSql(id, "original_metric");
        tableChecks.clear();
        var original = reviewResponse(get(review, aliceCookie), 200, TOKEN_PREFIX, "mock-airflow", "servicePrincipalClientId");
        assertEquals(approval.at("/result/dagId"), original.path("dagId"));
        assertEquals(approval.path("payloadSha256"), original.path("payloadSha256"));
        assertTrue(original.path("definitionMatches").asBoolean());
        assertEquals("MATCHED", original.at("/tasks/0/status").asText());
        assertFalse(original.at("/tasks/0").has("taskKey"));
        assertFalse(original.at("/tasks/0").has("dependsOn"));
        assertEquals(sql, original.at("/tasks/0/sql").asText());
        assertEquals("TRINO", original.at("/tasks/0/engine").asText());
        assertFalse(original.at("/tasks/0/readOnly").asBoolean(true));

        // Once released, the Git snapshot stays active while the next draft changes.
        mockUpstream.createContext("/api/v2/dags/", ex -> upstream.airflow(ex,
                approval.at("/result/dagId").asText(), approval.get("payloadSha256").asText()));
        upstream.approver = "lead";
        upstream.loaded = true;
        String approvalPath = "/ws/api/v1/approvals/" + id;
        assertEquals("EXECUTED", assertGitPhase(approvalPath, "PUBLISHED").path("status").asText());
        reviewResponse(get(approvalPath, aliceCookie), 200, "original_metric");
        String job = "/ws/api/v1/jobs/" + jobId;
        var edit = put(job, aliceCookie, Map.of("scheduleCron", "0 3 * * *", "tasks", List.of(Map.of(
                "name", "load", "engine", "TRINO", "cid", "10", "catalog", "lake", "schema", "sales",
                "readOnly", false, "sql", sql.replace("original_metric", "replacement_metric")))));
        assertEquals(200, edit.statusCode(), edit.body());
        var changed = reviewResponse(get(review, aliceCookie), 200, "original_metric", "replacement_metric");
        assertFalse(changed.path("definitionMatches").asBoolean(true));
        assertEquals(original.path("definitionSha256"), changed.path("definitionSha256"));
        assertEquals("0 2 * * *", changed.path("scheduleCron").asText());
        assertEquals("CHANGED", changed.at("/tasks/0/status").asText());
        assertFalse(changed.at("/tasks/0").has("sql"));
        assertEquals(200, put(job, aliceCookie, Map.of("tasks", List.of())).statusCode());
        var missing = reviewResponse(get(review, aliceCookie), 200, "original_metric", "replacement_metric");
        assertEquals("UNAVAILABLE", missing.at("/tasks/0/status").asText());
        assertFalse(missing.at("/tasks/0").has("sql"));
        assertEquals(1, upstream.submissions.size());
        assertTrue(upstream.triggers.isEmpty());
        assertTrue(tableChecks.isEmpty());
        assertTrue(executedSqls.isEmpty());
    }

    private HttpResponse<String> etlOaDecision(String id, String decision)
            throws Exception
    {
        String body = WorkspaceJson.write(Map.of("approvalId", id, "externalOaId", "oa-" + id,
                "approverAccount", "lead", "decision", decision));
        return postRaw("/ws/api/v1/approvals/oa-callback", body, "sha256=" + hmac(OA_SECRET, body));
    }

    private void assertEtlApprovalBlocked(String id, String code)
            throws Exception
    {
        String path = "/ws/api/v1/approvals/" + id;
        for (var response : List.of(post(path + "/approve", leadCookie, Map.of()), etlOaDecision(id, "APPROVE"))) {
            assertEquals(409, response.statusCode(), response.body());
            assertEquals(code, WorkspaceJson.tryParse(response.body()).path("code").asText());
            assertFalse(response.body().contains("metric"));
        }
        var pending = WorkspaceJson.tryParse(get(path, aliceCookie).body());
        assertEquals("PENDING", pending.path("status").asText());
        for (String key : List.of("approverAccount", "externalOaId", "decidedAt", "expiresAt")) {
            assertFalse(pending.hasNonNull(key), key);
        }
        assertTrue(executedSqls.isEmpty());
        assertTrue(airflowConfs.isEmpty());
    }

    @Test
    void deletedJobBlocksReviewAndBothApprovalsButStillAllowsRejection() throws Exception
    {
        String job = createGitJob("SELECT private_metric FROM lake.sales.events");
        String id = submitLocalReview(job).get("id").asText();
        String path = "/ws/api/v1/approvals/" + id;
        assertEquals(200, get(path + "/etl-review", aliceCookie).statusCode());
        var deletion = HttpRequest.newBuilder(URI.create(baseUrl + "/ws/api/v1/jobs/" + job))
                .header("Cookie", aliceCookie).DELETE().build();
        assertEquals(204, http.send(deletion, HttpResponse.BodyHandlers.discarding()).statusCode());
        reviewResponse(get(path + "/etl-review", otherTenantCookie), 404, job, "private_metric");
        var stale = reviewResponse(get(path + "/etl-review", leadCookie), 409, job, "private_metric");
        assertEquals("JOB_UNAVAILABLE", stale.path("code").asText());
        assertEtlApprovalBlocked(id, "JOB_UNAVAILABLE");
        var rejected = post(path + "/reject", leadCookie, Map.of("comment", "作业已删除"));
        assertEquals(200, rejected.statusCode(), rejected.body());
        assertEquals("REJECTED", WorkspaceJson.tryParse(rejected.body()).path("status").asText());
    }

    @Test
    void brokenEtlSnapshotWithMatchingDigestCanOnlyBeClosed() throws Exception
    {
        String id = submitLocalReview(createGitJob("SELECT private_metric FROM lake.sales.events")).get("id").asText();
        jdbi.useHandle(h -> {
            String raw = h.createQuery("SELECT payload_json FROM ws_approval WHERE id=:id")
                    .bind("id", id).mapTo(String.class).one();
            var payload = (ObjectNode) WorkspaceJson.tryParse(raw);
            payload.remove("servicePrincipalClientId");
            String broken = ApprovalStore.canonicalJson(payload);
            assertEquals(1, h.execute("UPDATE ws_approval SET payload_json=?, payload_sha256=? WHERE id=?",
                    broken, ApprovalStore.sha256Hex(broken), id));
        });
        assertEtlApprovalBlocked(id, "PAYLOAD_MISMATCH");
        var withdrawn = post("/ws/api/v1/approvals/" + id + "/withdraw", aliceCookie, Map.of());
        assertEquals(200, withdrawn.statusCode(), withdrawn.body());
        assertEquals("WITHDRAWN", WorkspaceJson.tryParse(withdrawn.body()).path("status").asText());
    }

    @Test
    void etlDecisionsDoNotRequireOrGrantAccessToJobSql() throws Exception
    {
        for (boolean oa : List.of(false, true)) {
            String id = submitLocalReview(createGitJob("SELECT private_metric FROM lake.sales.events")).get("id").asText();
            String path = "/ws/api/v1/approvals/" + id;
            tableChecks.clear();
            reviewResponse(get(path + "/etl-review", leadCookie), 404, "private_metric");
            var approved = oa ? etlOaDecision(id, "APPROVE") : post(path + "/approve", leadCookie, Map.of());
            assertEquals(200, approved.statusCode(), approved.body());
            assertEquals("APPROVED", WorkspaceJson.tryParse(approved.body()).path("status").asText());
            assertFalse(approved.body().contains("private_metric"));
            if (oa) assertEquals(200, etlOaDecision(id, "APPROVE").statusCode());
            reviewResponse(get(path + "/etl-review", leadCookie), 404, "private_metric");
            assertTrue(tableChecks.isEmpty());
            assertTrue(airflowConfs.isEmpty());
        }
    }

    @Test
    void etlReviewRejectsTamperedPayloadAndOtherApprovalKinds()
            throws Exception
    {
        String jobId = createGitJob("SELECT sensitive_metric FROM lake.sales.events");
        String id = submitLocalReview(jobId).path("id").asText();
        String path = "/ws/api/v1/approvals/" + id + "/etl-review";
        assertEquals(200, get(path, aliceCookie).statusCode());
        jdbi.useHandle(h -> assertEquals(1, h.execute("""
                UPDATE ws_approval SET payload_json = replace(payload_json, 'sensitive_metric', 'tampered_metric')
                WHERE tenant = 'sales' AND id = ? AND payload_json LIKE '%sensitive_metric%'
                """, id)));
        var corrupted = reviewResponse(get(path, aliceCookie), 409, "sensitive_metric", "tampered_metric");
        assertEquals("PAYLOAD_MISMATCH", corrupted.path("code").asText());
        assertEtlApprovalBlocked(id, "PAYLOAD_MISMATCH");
        var rejected = etlOaDecision(id, "REJECT");
        assertEquals(200, rejected.statusCode(), rejected.body());
        assertEquals("REJECTED", WorkspaceJson.tryParse(rejected.body()).path("status").asText());

        var ddl = post("/ws/api/v1/approvals", aliceCookie, Map.of("kind", "TABLE_DDL", "reason", "调整字段",
                "payload", Map.of("engine", "TRINO", "cid", "10", "catalog", "lake", "schema", "sales",
                        "sql", "ALTER TABLE lake.sales.events ADD COLUMN ddl_marker BIGINT")));
        assertEquals(201, ddl.statusCode(), ddl.body());
        String ddlId = WorkspaceJson.tryParse(ddl.body()).path("id").asText();
        var other = reviewResponse(get("/ws/api/v1/approvals/" + ddlId + "/etl-review", aliceCookie), 400, "ddl_marker");
        assertEquals("NOT_ETL_RELEASE", other.path("code").asText());
    }

    private void enableGitReleases(GitReviewAdapter adapter)
    {
        String config = """
                {"airflowUrl":"%s","repositories":[
                  {"id":"sales","label":"Sales","tenant":"sales","project":"42","branch":"main","root":"dags",
                   "bundle":"sales-bundle","runnerDagId":"shared","reviewers":["lead","alice"]}]}
                """.formatted(upUrl);
        gitReleases = new GitReleaseService(jdbi, principalStore, approvalStore, engStore, store, http, config, adapter, "mock-airflow");
        approvalService.enableGitReleases(gitReleases);
    }

    private String createGitJob(String sql)
            throws Exception
    {
        HttpResponse<String> job = post("/ws/api/v1/jobs", aliceCookie, Map.of(
                "name", "Git 订单发布", "scheduleCron", "0 2 * * *",
                "tasks", List.of(Map.of("name", "load", "engine", "TRINO", "cid", "10", "catalog", "lake",
                        "schema", "sales", "readOnly", false, "sql", sql))));
        assertEquals(201, job.statusCode(), job.body());
        return WorkspaceJson.tryParse(job.body()).path("id").asText();
    }

    private JsonNode submitGitRelease(String jobId, String repositoryId, int expectedStatus)
            throws Exception
    {
        String spId = WorkspaceJson.tryParse(get("/ws/api/v1/principals?kind=SERVICE_PRINCIPAL", leadCookie).body())
                .at("/principals/0/id").asText();
        HttpResponse<String> submitted = post("/ws/api/v1/approvals", aliceCookie, Map.of(
                "kind", "ETL_RELEASE", "reason", "每日订单生产发布",
                "payload", Map.of("jobId", jobId, "servicePrincipalId", spId,
                        "repositoryId", repositoryId, "directory", "orders")));
        assertEquals(expectedStatus, submitted.statusCode(), submitted.body());
        return WorkspaceJson.tryParse(submitted.body());
    }

    @Test
    void gitRejectsPausedScheduledDraftBeforeAndDuringPreflight() throws Exception
    {
        var upstream = new GitReleaseUpstream();
        enableGitReleases(upstream);
        var draft = post("/ws/api/v1/jobs", aliceCookie, Map.of(
                "name", "维测准备", "tags", List.of("可视化数据准备"), "enabled", false, "scheduleCron", "0 2 * * *",
                "tasks", List.of(Map.of("name", "日报", "engine", "TRINO", "cid", "10", "catalog", "datalake",
                        "schema", "device", "readOnly", true, "sql", "SELECT id FROM datalake.device.activation"))));
        assertEquals(201, draft.statusCode(), draft.body());
        String id = WorkspaceJson.tryParse(draft.body()).get("id").asText();
        String path = "/ws/api/v1/jobs/" + id;
        assertEquals("SCHEDULE_PAUSED", submitGitRelease(id, "sales", 409).path("code").asText());
        assertTrue(tableChecks.isEmpty());
        assertEquals(200, put(path, aliceCookie, Map.of("enabled", true)).statusCode());
        onTableCheck = () -> jdbi.useHandle(h -> h.execute("UPDATE ws_job SET enabled=false WHERE id=?", id));
        assertEquals("SCHEDULE_PAUSED", submitGitRelease(id, "sales", 409).path("code").asText());
        assertEquals(1, tableChecks.size());
        assertTrue(upstream.submissions.isEmpty());
        assertEquals(0L, jdbi.withHandle(h -> h.createQuery("SELECT COUNT(*) FROM ws_approval").mapTo(Long.class).one()).longValue());
        onTableCheck = () -> {};
        assertEquals(200, put(path, aliceCookie, Map.of("enabled", true)).statusCode());
        assertEquals("GIT_PENDING", submitGitRelease(id, "sales", 201).get("status").asText());
        assertEquals(1, upstream.submissions.size());
        assertTrue(airflowConfs.isEmpty());
    }

    @Test
    void gitSubmissionRechecksPausedScheduleAfterPreflightAndLocksPendingReview() throws Exception
    {
        var upstream = new GitReleaseUpstream();
        enableGitReleases(upstream);
        var query = store.createQuery("sales", "alice", "维测日报", "", "SELECT id FROM lake.sales.orders",
                null, "10", "lake", "sales", "TRINO", List.of());
        String path = "/ws/api/v1/queries/" + query.get("id") + "/schedules";
        var created = post(path, aliceCookie, Map.of("name", "日报", "scheduleCron", "15 1 * * *", "timezone", "Asia/Shanghai",
                "enabled", true, "expectedQueryUpdatedAt", query.get("updatedAt")));
        assertEquals(201, created.statusCode(), created.body());
        String id = WorkspaceJson.tryParse(created.body()).get("id").asText();
        // Force a competing writer exactly between ACL preflight and the approval INSERT.
        onTableCheck = () -> jdbi.useHandle(h -> h.execute(
                "UPDATE ws_job SET enabled=false, updated_at=clock_timestamp() WHERE id=?", id));
        var blocked = submitGitRelease(id, "sales", 409);
        assertEquals("SCHEDULE_PAUSED", blocked.path("code").asText());
        assertTrue(upstream.submissions.isEmpty());
        assertEquals(0L, jdbi.withHandle(h -> h.createQuery("SELECT COUNT(*) FROM ws_approval").mapTo(Long.class).one()).longValue());
        onTableCheck = () -> {};
        var paused = WorkspaceJson.tryParse(get(path, aliceCookie).body()).at("/jobs/0");
        var resumed = put(path + "/" + id, aliceCookie, Map.of("name", "日报", "scheduleCron", "15 1 * * *", "timezone", "Asia/Shanghai",
                "enabled", true, "expectedUpdatedAt", paused.get("updatedAt").asText()));
        assertEquals(200, resumed.statusCode(), resumed.body());
        assertEquals("GIT_PENDING", submitGitRelease(id, "sales", 201).get("status").asText());
        var pending = WorkspaceJson.tryParse(get(path, aliceCookie).body()).at("/jobs/0");
        assertTrue(pending.path("scheduleLocked").asBoolean());
        var attempted = put(path + "/" + id, aliceCookie, Map.of("name", "日报", "scheduleCron", "", "timezone", "Asia/Shanghai",
                "enabled", false, "expectedUpdatedAt", pending.get("updatedAt").asText()));
        assertEquals(409, attempted.statusCode(), attempted.body());
        assertEquals(1, upstream.submissions.size());
    }

    @Test
    void missingGitAdapterRejectsReleaseBeforeCreatingApproval()
            throws Exception
    {
        enableGitReleases(null);
        String jobId = createGitJob("INSERT INTO lake.sales.orders_daily SELECT 1");
        HttpResponse<String> choices = get("/ws/api/v1/etl/repositories?jobId=" + jobId, aliceCookie);
        assertEquals(200, choices.statusCode(), choices.body());
        assertTrue(WorkspaceJson.tryParse(choices.body()).path("enabled").asBoolean());
        assertFalse(WorkspaceJson.tryParse(choices.body()).path("connected").asBoolean(true));
        JsonNode error = submitGitRelease(jobId, "sales", 503);
        assertEquals("GIT_REVIEW_NOT_CONFIGURED", error.path("code").asText());
        long approvals = jdbi.withHandle(h -> h.createQuery("SELECT count(*) FROM ws_approval").mapTo(Long.class).one());
        assertEquals(0L, approvals);
        assertTrue(airflowConfs.isEmpty());
        assertTrue(tableChecks.isEmpty(), "No Git adapter is installed, so no SQL should be sent for checking");
    }

    @Test
    void failedGitCommitDoesNotOpenReviewOrPublishAndRetriesTheSameRequest()
            throws Exception
    {
        GitReleaseUpstream upstream = new GitReleaseUpstream();
        enableGitReleases(upstream);
        upstream.failCommit = true;
        String jobId = createGitJob("INSERT INTO lake.sales.orders_daily SELECT 1");
        JsonNode failed = submitGitRelease(jobId, "sales", 201);
        mockUpstream.createContext("/api/v2/dags/", ex -> upstream.airflow(
                ex, failed.at("/result/dagId").asText(), failed.path("payloadSha256").asText()));
        assertEquals("SUBMIT_FAILED", failed.at("/result/phase").asText(), failed::toString);
        assertEquals("GIT_PENDING", failed.path("status").asText());
        assertEquals(1, upstream.submissions.size());
        assertFalse(failed.path("result").hasNonNull("reviewUrl"));
        assertEquals(403, post("/ws/api/v1/jobs/" + jobId + "/run", aliceCookie, Map.of()).statusCode());
        assertTrue(airflowConfs.isEmpty());
        assertTrue(upstream.triggers.isEmpty());

        assertEquals(200, put("/ws/api/v1/jobs/" + jobId, aliceCookie, Map.of("scheduleCron", "0 3 * * *")).statusCode());
        upstream.failCommit = false;
        assertGitPhase("/ws/api/v1/approvals/" + failed.path("id").asText(), "REVIEWING");
        assertEquals(2, upstream.submissions.size());
        assertEquals(upstream.submissions.getFirst(), upstream.submissions.getLast());
    }

    private record PublishedDateJob(String id, String approvalId, String digest)
    {
        String path() { return "/ws/api/v1/jobs/" + id; }

        Map<String, Object> confirm(Map<String, Object> range, String... ready)
        {
            var request = new LinkedHashMap<>(range);
            request.put("approvalId", approvalId);
            request.put("payloadSha256", digest);
            request.put("requestKey", UUID.randomUUID().toString());
            request.put("previewReadyDates", List.of(ready));
            return request;
        }
    }

    private ArrayNode qualityTasks(String owner) throws Exception
    {
        String path = "/ws/api/v1/prep-flows";
        var flow = qualityFlow(List.of(Map.of("type", "QUALITY", "ruleKey", "valid_counts", "action", "FAIL",
                "column", "successes", "op", "<=", "otherColumn", "attempts")));
        var saved = post(path, owner, flow);
        assertEquals(201, saved.statusCode(), saved.body());
        String id = WorkspaceJson.tryParse(saved.body()).path("id").asText();
        var compiled = post(path + "/compile", owner, flow);
        assertEquals(200, compiled.statusCode(), compiled.body());
        var plan = WorkspaceJson.tryParse(compiled.body());
        var source = WorkspaceJson.MAPPER.createObjectNode().put("cid", "10").put("engine", "TRINO")
                .put("catalog", "datalake").put("schema", "terminal_ops").put("readOnly", true);
        var check = source.deepCopy().put("name", "检查解锁次数").put("taskKey", "quality_valid_counts")
                .put("sql", plan.at("/qualityChecks/0/sql").asText());
        check.putArray("dependsOn");
        check.putObject("qualitySource").put("flowId", id).put("ruleKey", "valid_counts").put("policy", "FAIL");
        source.put("name", "指纹解锁明细").put("taskKey", "prepared_result").put("sql", plan.get("compiledSql").asText());
        source.putArray("dependsOn").add("quality_valid_counts");
        return WorkspaceJson.MAPPER.createArrayNode().add(check).add(source);
    }

    private String qualityJobId(ArrayNode tasks) throws Exception
    {
        var created = post("/ws/api/v1/jobs", aliceCookie, Map.of("name", "指纹质量作业",
                "timezone", "Asia/Shanghai", "scheduleCron", "0 6 * * *", "tasks", tasks));
        assertEquals(201, created.statusCode(), created.body());
        return WorkspaceJson.tryParse(created.body()).path("id").asText();
    }

    private PublishedDateJob publishQualityJob(GitReleaseUpstream upstream) throws Exception
    {
        enableGitReleases(upstream);
        return publishGitJob(upstream, qualityJobId(qualityTasks(aliceCookie)));
    }

    @Test
    void qualityReleaseFreezesTheCompilerChecksAndDoesNotReadTheFlowOnDispatch() throws Exception
    {
        var upstream = new GitReleaseUpstream();
        var release = publishQualityJob(upstream);
        String payload = jdbi.withHandle(h -> h.createQuery("SELECT payload_json FROM ws_approval WHERE id=:id")
                .bind("id", release.approvalId()).mapTo(String.class).one());
        assertEquals(release.digest(), ApprovalStore.sha256Hex(payload));
        JsonNode tasks = WorkspaceJson.tryParse(payload).path("tasks");
        assertEquals(2, tasks.size());
        assertTrue(tasks.findValues("qualitySource").isEmpty());
        assertEquals("quality_valid_counts", tasks.at("/0/taskKey").asText());
        assertEquals("prepared_result", tasks.at("/1/taskKey").asText());
        assertFalse(tasks.get(1).has("quality"));
        var node = tasks.get(0);
        assertEquals(WorkspaceJson.MAPPER.valueToTree(Map.of("ruleKey", "valid_counts", "policy", "FAIL",
                "ruleSha256", QualityBinding.digest(node, "valid_counts", "FAIL"))), node.get("quality"));
        assertTrue(QualityBinding.valid(node));
        assertTrue(node.path("sql").asText().contains("\nHAVING "));
        assertEquals(List.of(5L, 3L), prepSampleCounts(QualityBinding.countSql(node)));
        var review = get("/ws/api/v1/approvals/" + release.approvalId() + "/etl-review", aliceCookie);
        assertEquals(200, review.statusCode(), review.body());
        assertTrue(WorkspaceJson.tryParse(review.body()).path("definitionMatches").asBoolean(), review.body());
        assertTrue(tableChecks.stream().anyMatch(check -> check.sql().equals(node.get("sql").asText())));
        tableChecks.clear();
        denyTableAccess = true;
        jdbi.useHandle(h -> h.execute("UPDATE ws_prep_flow SET steps_json='[]' WHERE owner='alice'"));
        var run = post(release.path() + "/run", aliceCookie, Map.of());
        assertEquals(200, run.statusCode(), run.body());
        assertEquals("SUCCEEDED", WorkspaceJson.tryParse(run.body()).path("status").asText());
        assertEquals(1, upstream.triggers.size());
        assertFalse(upstream.triggers.getFirst().path("conf").has("tasks"));
        assertTrue(tableChecks.isEmpty());
    }

    @Test
    void qualityReleaseRejectsForgedTasksPrivateFlowsAndChangesDuringPreflight() throws Exception
    {
        var upstream = new GitReleaseUpstream();
        enableGitReleases(upstream);
        ArrayNode tasks = qualityTasks(aliceCookie);
        for (var field : List.of("quality", "readOnly", "queryId", "taskKey", "dependsOn")) {
            var invalid = tasks.deepCopy();
            var check = (ObjectNode) invalid.get(0);
            switch (field) {
                case "quality" -> check.putObject("quality").put("ruleKey", "forged");
                case "readOnly" -> check.put("readOnly", false);
                case "queryId" -> check.put("queryId", "other");
                case "taskKey" -> ((ObjectNode) invalid.get(1)).put("taskKey", "another_task");
                case "dependsOn" -> ((ObjectNode) invalid.get(1)).putArray("dependsOn");
            }
            var created = post("/ws/api/v1/jobs", aliceCookie, Map.of("name", "无效质量作业", "tasks", invalid));
            assertEquals(400, created.statusCode(), created.body());
        }
        // Prep flows without an explicit ACL are readable by every tenant member.
        String runner = loginCookie("runner");
        var privateTasks = qualityTasks(runner);
        String flowId = privateTasks.at("/0/qualitySource/flowId").asText();
        String flowPath = "/ws/api/v1/prep-flows/" + flowId;
        assertEquals(200, get(flowPath, aliceCookie).statusCode());
        var restricted = put("/ws/api/v1/acl/prep_flow/" + flowId, runner, Map.of("entries", List.of(
                Map.of("granteeKind", "USER", "granteeId", "runner", "permission", "OWNER"))));
        assertEquals(200, restricted.statusCode(), restricted.body());
        assertEquals(200, get(flowPath, runner).statusCode());
        assertEquals(404, get(flowPath, aliceCookie).statusCode());
        submitGitRelease(qualityJobId(privateTasks), "sales", 404);
        assertTrue(tableChecks.isEmpty());
        assertTrue(upstream.submissions.isEmpty());
        String job = qualityJobId(tasks);
        for (String field : List.of("sql", "cid", "catalog", "schema", "engine", "policy", "result")) {
            var invalid = tasks.deepCopy();
            var check = (ObjectNode) invalid.get(0);
            switch (field) {
                case "result" -> ((ObjectNode) invalid.get(1)).put("sql", "SELECT 1");
                case "policy" -> ((ObjectNode) check.get("qualitySource")).put("policy", "KEEP");
                case "engine" -> check.put("engine", "SPARK");
                case "sql" -> check.put("sql", "SELECT 0 AS checked_rows, 0 AS failed_rows");
                default -> check.put(field, "other");
            }
            assertEquals(200, put("/ws/api/v1/jobs/" + job, aliceCookie, Map.of("tasks", invalid)).statusCode());
            assertEquals("QUALITY_SOURCE_CHANGED", submitGitRelease(job, "sales", 409).path("code").asText());
        }
        assertTrue(tableChecks.isEmpty());
        assertEquals(200, put("/ws/api/v1/jobs/" + job, aliceCookie, Map.of("tasks", tasks)).statusCode());
        onTableCheck = () -> jdbi.useHandle(h -> h.execute("UPDATE ws_prep_flow SET steps_json='[]' WHERE id=?",
                tasks.at("/0/qualitySource/flowId").asText()));
        assertEquals("QUALITY_SOURCE_CHANGED", submitGitRelease(job, "sales", 409).path("code").asText());
        assertFalse(tableChecks.isEmpty());
        assertTrue(upstream.submissions.isEmpty());
    }

    private PublishedDateJob publishDateJob(GitReleaseUpstream upstream, ZoneId publishedZone) throws Exception
    {
        String sql = "SELECT COUNT(*) FROM datalake.terminal_ops.fold_fingerprint WHERE dt = DATE '${business_date}'";
        return publishDateJob(upstream, publishedZone,
                List.of(Map.of("name", "汇总", "cid", "10", "sql", sql, "businessDateOffsetDays", -1)));
    }

    private PublishedDateJob publishDateJob(GitReleaseUpstream upstream, ZoneId publishedZone, List<?> tasks) throws Exception
    {
        enableGitReleases(upstream);
        var created = post("/ws/api/v1/jobs", aliceCookie, Map.of(
                "name", "指纹日批次", "timezone", publishedZone.getId(), "scheduleCron", "0 6 * * *",
                "tasks", tasks));
        assertEquals(201, created.statusCode(), created.body());
        var draft = WorkspaceJson.tryParse(created.body());
        assertEquals(-1, draft.path("businessDateOffsetDays").asInt());
        assertFalse(draft.has("runBusinessDateOffsetDays"));
        assertFalse(draft.has("runTimezone"));
        return publishGitJob(upstream, draft.path("id").asText());
    }

    private PublishedDateJob publishGitJob(GitReleaseUpstream upstream, String id) throws Exception
    {
        JsonNode approval = submitGitRelease(id, "sales", 201);
        String digest = approval.path("payloadSha256").asText();
        mockUpstream.createContext("/api/v2/dags/", ex -> upstream.airflow(ex, approval.at("/result/dagId").asText(), digest));
        upstream.approver = "lead";
        upstream.loaded = true;
        assertGitPhase("/ws/api/v1/approvals/" + approval.path("id").asText(), "PUBLISHED");
        return new PublishedDateJob(id, approval.path("id").asText(), digest);
    }

    @Test
    void gitTimelineUsesTheDispatchedGraphAndRechecksViewerAccessAfterAirflowResponds() throws Exception
    {
        var upstream = new GitReleaseUpstream();
        String source = " FROM datalake.terminal_ops.fold_fingerprint WHERE dt = DATE '${business_date}'";
        var release = publishDateJob(upstream, ZoneId.of("Asia/Shanghai"), List.of(
                Map.of("name", "检查样本", "cid", "10", "sql", "SELECT COUNT(*)" + source,
                        "taskKey", "samples", "dependsOn", List.of(), "businessDateOffsetDays", -1),
                Map.of("name", "汇总解锁", "cid", "10", "sql", "SELECT SUM(successes)" + source,
                        "taskKey", "rollup", "dependsOn", List.of("samples"), "businessDateOffsetDays", -1)));
        String reader = loginCookie("runner");
        var grant = put("/ws/api/v1/acl/job/" + release.id(), aliceCookie,
                Map.of("entries", List.of(Map.of("granteeId", "runner", "permission", "VIEWER"))));
        assertEquals(200, grant.statusCode(), grant.body());
        tableChecks.clear();
        denyTableAccess = true;
        String day = "2024-02-29";
        var queued = backfillResponse(post(release.path() + "/backfills", aliceCookie,
                release.confirm(Map.of("from", day, "to", day, "failedOnly", false), day)));
        String id = queued.at("/days/0/runId").asText();
        String run = "/ws/api/v1/runs/" + id;
        String timeline = run + "/timeline";
        assertEmptyTimeline(get(timeline, reader));
        assertTrue(upstream.triggers.isEmpty());

        gitReleases.refresh();
        assertEquals("uqp_" + id, upstream.triggers.getFirst().path("dag_run_id").asText());
        upstream.taskOrigin = jdbi.withHandle(h -> h.createQuery("SELECT started_at FROM ws_job_run WHERE id=:id")
                .bind("id", id).map((rs, ctx) -> rs.getTimestamp(1).toInstant()).one());
        var draft = put(release.path(), aliceCookie, Map.of("tasks", List.of(
                Map.of("name", "下一版", "sql", "SELECT 123", "taskKey", "next_draft", "dependsOn", List.of()))));
        assertEquals(200, draft.statusCode(), draft.body());
        assertEquals(404, get(timeline, otherTenantCookie).statusCode());
        assertEquals(404, get(timeline, leadCookie).statusCode());
        assertEquals(403, get(run + "/airflow-logs", reader).statusCode());
        assertTrue(upstream.taskReads.isEmpty());

        var result = get(timeline, reader);
        assertEquals(200, result.statusCode(), result.body());
        // Exact projection excludes rendered SQL, logs, operator credentials, and unpublished nodes.
        assertEquals(WorkspaceJson.tryParse("""
                {"tasks":[
                    {"taskKey":"samples","status":"SUCCEEDED","attempts":1,"offsetMs":1000,"queueMs":500,"durationMs":1250},
                    {"taskKey":"rollup","status":"SUCCEEDED","attempts":2,"offsetMs":4000,"queueMs":500,"durationMs":1250}
                ]}
                """), WorkspaceJson.tryParse(result.body()));
        assertEquals(List.of("limit=100&offset=0&order_by=id"), upstream.taskReads);

        upstream.onTaskRead = () -> jdbi.useHandle(h -> h.execute(
                "DELETE FROM ws_acl WHERE resource_kind='job' AND resource_id=? AND grantee_id='runner'", release.id()));
        assertEquals(404, get(timeline, reader).statusCode(), "Read grant revoked during the request");
        assertEquals(404, get(timeline, reader).statusCode());
        assertEquals(2, upstream.taskReads.size(), "Access must be checked before contacting Airflow");
        assertTrue(tableChecks.isEmpty(), tableChecks::toString);
    }

    private static void assertEmptyTimeline(HttpResponse<String> response)
    {
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(WorkspaceJson.MAPPER.valueToTree(Map.of("tasks", List.of())), WorkspaceJson.tryParse(response.body()));
    }

    private static Map<String, Object> dailyNode(String key, String... parents)
    {
        return Map.of("name", key, "taskKey", key, "dependsOn", List.of(parents), "cid", "10", "businessDateOffsetDays", -1,
                "sql", "SELECT COUNT(*) FROM datalake.terminal_ops.fold_fingerprint WHERE dt = DATE '${business_date}'");
    }

    private static ObjectNode repairPreview(HttpResponse<String> response, boolean canSubmit)
    {
        assertEquals(200, response.statusCode(), response.body());
        var preview = (ObjectNode) WorkspaceJson.tryParse(response.body());
        assertTrue(preview.path("canSubmit").isBoolean(), response.body());
        assertEquals(canSubmit, preview.get("canSubmit").asBoolean(), response.body());
        if (!canSubmit) assertFalse(preview.path("reason").asText("").isBlank(), response.body());
        if (canSubmit) assertTrue(preview.path("previewSha256").asText().matches("[0-9a-f]{64}"), response.body());
        else assertEquals("", preview.path("previewSha256").textValue());
        assertTrue(preview.path("inheritedKeys").isArray(), response.body());
        assertFalse(response.body().contains("SELECT"));
        assertFalse(response.body().contains("sa-sales-etl"));
        return preview;
    }

    private static ObjectNode confirmRepair(JsonNode preview)
    {
        var request = WorkspaceJson.MAPPER.createObjectNode().put("requestKey", UUID.randomUUID().toString());
        for (String key : List.of("selectedKeys", "effectiveKeys", "previewSha256")) request.set(key, preview.get(key));
        return request;
    }

    @Test
    void repairPreviewUsesThePublishedGraphAndLiveFailureWithoutChangingRuns() throws Exception
    {
        var upstream = new GitReleaseUpstream();
        var release = publishDateJob(upstream, ZoneId.of("Asia/Shanghai"), List.of(
                dailyNode("samples"), dailyNode("attempts"), dailyNode("rollup", "samples", "attempts"),
                dailyNode("publish", "rollup"), dailyNode("audit")));
        String runner = loginCookie("runner");
        String acl = "/ws/api/v1/acl/job/" + release.id();
        assertEquals(200, put(acl, aliceCookie, Map.of("entries", List.of(
                Map.of("granteeId", "runner", "permission", "VIEWER")))).statusCode());
        tableChecks.clear();
        denyTableAccess = true;
        upstream.failedDate = "2024-02-29";
        var failed = post(release.path() + "/run", aliceCookie, Map.of("businessDate", upstream.failedDate));
        assertEquals(200, failed.statusCode(), failed.body());
        var run = WorkspaceJson.tryParse(failed.body());
        assertEquals("FAILED", run.path("status").asText());
        String path = "/ws/api/v1/runs/" + run.path("id").asText() + "/repair-preview";
        var selection = Map.of("selectedKeys", List.of("samples"));
        upstream.taskOrigin = Instant.now();
        upstream.taskStates = Map.of("node_samples", "failed", "node_attempts", "failed",
                "node_rollup", "upstream_failed", "node_publish", "upstream_failed", "node_audit", "success");
        var draft = put(release.path(), aliceCookie, Map.of("tasks", List.of(dailyNode("next_draft"))));
        assertEquals(200, draft.statusCode(), draft.body());
        var original = repairRunSnapshot(release.id());
        assertEquals(1, original.size());
        assertEquals(404, post(path, otherTenantCookie, selection).statusCode());
        assertEquals(404, post(path, leadCookie, selection).statusCode());
        assertEquals(403, post(path, runner, selection).statusCode());
        assertFalse(upstream.polled);
        assertTrue(upstream.taskReads.isEmpty());

        assertEquals(200, put(acl, aliceCookie, Map.of("entries", List.of(
                Map.of("granteeId", "runner", "permission", "EDITOR", "actions", List.of("RUN"))))).statusCode());
        // A failed state from a different version must not authorize reading its nodes for a repair.
        upstream.polledVersion = GitReleaseUpstream.HEAD;
        var mismatch = post(path, runner, selection);
        assertEquals(502, mismatch.statusCode(), mismatch.body());
        assertEquals("AIRFLOW_RUN_VERSION_MISMATCH", WorkspaceJson.tryParse(mismatch.body()).path("code").asText());
        assertTrue(upstream.taskReads.isEmpty());
        upstream.polledVersion = null;
        var partial = post(path, runner, selection);
        var blocked = repairPreview(partial, false);
        assertTrue(upstream.polled);
        assertEquals(List.of("limit=100&offset=0&order_by=id"), upstream.taskReads);
        assertEquals(WorkspaceJson.tryParse("""
                {"selectedKeys":["samples"],"effectiveKeys":["samples","rollup","publish"],
                 "blockers":["attempts"],"outsideKeys":["attempts","audit"]}
                """), blocked.retain("selectedKeys", "effectiveKeys", "blockers", "outsideKeys"));
        var both = post(path, runner, Map.of("selectedKeys", List.of("samples", "attempts")));
        var complete = repairPreview(both, true);
        assertEquals(WorkspaceJson.tryParse("""
                {"selectedKeys":["samples","attempts"],"effectiveKeys":["samples","attempts","rollup","publish"],
                 "blockers":[],"outsideKeys":["audit"]}
                """), complete.retain("selectedKeys", "effectiveKeys", "blockers", "outsideKeys"));

        // The sibling is green, but without a durable data artifact the join cannot reuse its result.
        upstream.taskStates = Map.of("node_samples", "failed", "node_attempts", "success",
                "node_rollup", "upstream_failed", "node_publish", "upstream_failed", "node_audit", "success");
        var missingProof = repairPreview(post(path, runner, selection), false);
        assertEquals(WorkspaceJson.tryParse("[\"attempts\"]"), missingProof.path("inheritedKeys"));
        assertTrue(missingProof.path("blockers").isEmpty());
        var forgedApproval = confirmRepair(missingProof).put("previewSha256", "0".repeat(64));
        assertEquals(409, post(path.replace("/repair-preview", "/repair"), runner, forgedApproval).statusCode());
        for (var invalid : List.of(Map.of("selectedKeys", List.of("audit")),
                Map.of("selectedKeys", List.of("publish")), Map.of("selectedKeys", List.of("next_draft")),
                Map.of("selectedKeys", List.of("samples"), "sql", "SELECT 123"))) {
            assertEquals(400, post(path, runner, invalid).statusCode(), invalid::toString);
        }

        // A successful repair performed directly in Airflow supersedes our local FAILED status.
        upstream.failedDate = null;
        assertEquals(409, post(path, runner, selection).statusCode());
        upstream.failedDate = "2024-02-29";
        upstream.onTaskRead = () -> jdbi.useHandle(h -> h.execute(
                "UPDATE ws_acl SET job_run=false WHERE resource_kind='job' AND resource_id=? AND grantee_id='runner'", release.id()));
        assertEquals(403, post(path, runner, selection).statusCode(), "Run grant revoked during the task read");
        int reads = upstream.taskReads.size();
        jdbi.useHandle(h -> h.execute("UPDATE ws_job SET approved_approval_id=NULL,approved_payload_sha256=NULL WHERE id=?", release.id()));
        assertEquals(409, post(path, aliceCookie, selection).statusCode());
        assertEquals(reads, upstream.taskReads.size());
        assertEquals(original, repairRunSnapshot(release.id()));
        assertEquals(1, upstream.mutations.size(), "Only the original manual trigger may write to Airflow");
        assertTrue(airflowConfs.isEmpty());
        assertTrue(tableChecks.isEmpty(), tableChecks::toString);
    }

    @Test
    void repairDispatchesOnlyTheConfirmedFailedBranchAndKeepsTheOriginalRun() throws Exception
    {
        var upstream = new GitReleaseUpstream();
        var release = publishDateJob(upstream, ZoneId.of("Asia/Shanghai"), List.of(
                dailyNode("fingerprints"), dailyNode("rates", "fingerprints"),
                dailyNode("activations"), dailyNode("totals", "activations")));
        String viewer = loginCookie("runner");
        assertEquals(200, put("/ws/api/v1/acl/job/" + release.id(), aliceCookie, Map.of("entries", List.of(
                Map.of("granteeId", "runner", "permission", "VIEWER")))).statusCode());
        tableChecks.clear();
        denyTableAccess = true;
        String day = "2024-02-29";
        upstream.failedDate = day;
        var manual = post(release.path() + "/run", aliceCookie, Map.of("businessDate", day));
        assertEquals(200, manual.statusCode(), manual.body());
        var failed = WorkspaceJson.tryParse(manual.body());
        assertEquals("FAILED", failed.path("status").asText());
        String parent = failed.path("id").asText();
        var original = repairRunSnapshot(release.id()).getFirst();
        upstream.taskOrigin = Instant.now();
        upstream.taskStates = Map.of("node_fingerprints", "failed", "node_rates", "upstream_failed",
                "node_activations", "failed", "node_totals", "upstream_failed");
        String submit = "/ws/api/v1/runs/" + parent + "/repair";
        var preview = repairPreview(post(submit + "-preview", aliceCookie, Map.of("selectedKeys", List.of("fingerprints"))), true);
        assertEquals(WorkspaceJson.tryParse("[\"fingerprints\",\"rates\"]"), preview.path("effectiveKeys"));
        assertEquals(WorkspaceJson.tryParse("[\"activations\",\"totals\"]"), preview.path("outsideKeys"));
        assertTrue(preview.path("inheritedKeys").isEmpty());
        var confirm = confirmRepair(preview);
        var other = confirmRepair(repairPreview(post(submit + "-preview", aliceCookie,
                Map.of("selectedKeys", List.of("activations"))), true)).put("requestKey", confirm.get("requestKey").asText());

        int reads = upstream.taskReads.size();
        assertEquals(403, post(submit, viewer, confirm).statusCode());
        assertEquals(404, post(submit, otherTenantCookie, confirm).statusCode());
        assertEquals(404, post(submit, leadCookie, confirm).statusCode());
        assertEquals(reads, upstream.taskReads.size());
        assertEquals(400, post(release.path() + "/run", aliceCookie, Map.of("triggerType", "REPAIR")).statusCode());
        assertEquals(400, post(submit, aliceCookie, confirm.deepCopy().put("sql", "SELECT 123")).statusCode());
        assertEquals(409, post(submit, aliceCookie, confirm.deepCopy().put("previewSha256", "0".repeat(64))).statusCode());
        var narrower = confirm.deepCopy();
        narrower.putArray("effectiveKeys").add("fingerprints");
        assertEquals(409, post(submit, aliceCookie, narrower).statusCode());
        assertEquals(List.of(original), repairRunSnapshot(release.id()));

        var accepted = post(submit, aliceCookie, confirm);
        assertEquals(201, accepted.statusCode(), accepted.body());
        var receipt = WorkspaceJson.tryParse(accepted.body());
        String id = receipt.path("runId").asText();
        assertTrue(id.matches("run-fix-[0-9a-f]{12}"), accepted.body());
        assertEquals(parent, receipt.path("sourceRunId").asText());
        assertTrue(receipt.path("created").asBoolean());
        var replay = post(submit, aliceCookie, confirm);
        assertEquals(200, replay.statusCode(), replay.body());
        assertEquals(id, WorkspaceJson.tryParse(replay.body()).path("runId").asText());
        assertFalse(WorkspaceJson.tryParse(replay.body()).path("created").asBoolean(true));
        for (var reused : List.of(other, confirm.deepCopy().put("previewSha256", "0".repeat(64)))) {
            var conflict = post(submit, aliceCookie, reused);
            assertEquals(409, conflict.statusCode(), conflict.body());
            assertEquals("REQUEST_ID_CONFLICT", WorkspaceJson.tryParse(conflict.body()).path("code").asText());
        }
        assertEquals(409, post(release.path() + "/run", aliceCookie, Map.of("businessDate", day)).statusCode());
        assertEquals(1, upstream.triggers.size(), "The request handler must not dispatch to Airflow");
        int lineage = jdbi.withHandle(h -> h.createQuery("""
                        SELECT count(*) FROM ws_job_repair f
                        JOIN ws_audit_log a ON a.resource_id=f.repair_run_id AND a.resource_kind='job_run'
                        WHERE f.repair_run_id=:child AND f.source_run_id=:parent AND f.request_key=CAST(:key AS uuid)
                          AND f.selected_keys=CAST(:selected AS jsonb) AND f.effective_keys=CAST(:effective AS jsonb)
                          AND a.tenant='sales' AND a.account='alice' AND a.action='JOB_REPAIR' AND a.approval_id=:approval
                        """).bind("child", id).bind("parent", parent).bind("key", confirm.get("requestKey").asText())
                .bind("selected", confirm.get("selectedKeys").toString()).bind("effective", confirm.get("effectiveKeys").toString())
                .bind("approval", release.approvalId()).mapTo(int.class).one());
        assertEquals(1, lineage, "A replay must not duplicate either the repair plan or its audit entry");

        String path = "/ws/api/v1/runs/" + id;
        assertEquals(404, get(path, otherTenantCookie).statusCode());
        var queued = WorkspaceJson.tryParse(get(path, aliceCookie).body());
        assertEquals("REPAIR", queued.path("triggerType").asText(), queued::toString);
        assertEquals("QUEUED", queued.path("status").asText());
        assertEquals(parent, queued.path("sourceRunId").asText());
        for (String field : List.of("selectedKeys", "effectiveKeys", "inheritedKeys")) {
            assertEquals(preview.get(field), queued.path(field), field);
        }
        assertEquals(preview.get("outsideKeys"), queued.path("excludedKeys"));
        for (String internal : List.of("evidenceSha256", "previewSha256", "sa-sales-etl", "SELECT", runnerToken)) {
            assertFalse(queued.toString().contains(internal));
        }

        var decision = WorkspaceJson.MAPPER.createObjectNode()
                .put("tenant", "sales").put("servicePrincipalClientId", "sa-sales-etl")
                .put("jobId", release.id()).put("approvalId", release.approvalId())
                .put("payloadSha256", release.digest()).put("taskKey", "fingerprints")
                .put("sourceRunId", "uqp_" + id).put("businessDate", day);
        String route = "repair/decision";
        assertEquals(409, runnerPost(route, decision).statusCode(), "An undispatched plan cannot authorize execution");
        upstream.pending = true;
        // On this same business day only the original Airflow run failed.
        upstream.failedRunId = "uqp_" + parent;
        gitReleases.refresh();
        assertEquals(2, upstream.triggers.size());
        var dispatched = upstream.triggers.getLast();
        assertEquals("uqp_" + id, dispatched.path("dag_run_id").asText());
        assertEquals(WorkspaceJson.MAPPER.valueToTree(Map.of("businessDate", day, "runId", id,
                "approvalId", release.approvalId(), "payloadSha256", release.digest())), dispatched.path("conf"));
        assertEquals("RUNNING", WorkspaceJson.tryParse(get(path, aliceCookie).body()).path("status").asText());
        assertEquals(403, post("/ws/api/v1/internal/etl/" + route, aliceCookie, decision).statusCode());
        assertEquals(403, runnerPost(route, decision.deepCopy().put("tenant", "finance")).statusCode());
        assertEquals(403, runnerPost(route, decision.deepCopy().put("servicePrincipalClientId", "another")).statusCode());
        assertEquals(400, runnerPost(route, decision.deepCopy().put("sql", "SELECT 123")).statusCode());
        assertEquals(409, runnerPost(route, decision.deepCopy().put("businessDate", "2024-02-28")).statusCode());
        for (String key : List.of("fingerprints", "rates", "activations", "totals")) {
            var result = runnerPost(route, decision.deepCopy().put("taskKey", key));
            assertEquals(200, result.statusCode(), result.body());
            String action = Set.of("fingerprints", "rates").contains(key) ? "EXECUTE" : "EXCLUDE";
            assertEquals(WorkspaceJson.MAPPER.valueToTree(Map.of("action", action, "taskKey", key,
                    "sourceRunId", "uqp_" + id)), WorkspaceJson.tryParse(result.body()));
        }

        // Only the new run completes. The original branch failure and its history must survive.
        upstream.pending = false;
        jdbi.useHandle(h -> h.execute("UPDATE ws_job_run SET started_at=NOW()-INTERVAL '1 minute' WHERE id=?", id));
        upstream.polledVersion = GitReleaseUpstream.HEAD;
        gitReleases.refresh();
        assertEquals("RUNNING", WorkspaceJson.tryParse(get(path, aliceCookie).body()).path("status").asText());
        assertEquals(2, upstream.triggers.size());
        upstream.polledVersion = null;
        gitReleases.refresh();
        var done = WorkspaceJson.tryParse(get(path, aliceCookie).body());
        assertEquals("SUCCEEDED", done.path("status").asText(), done::toString);
        assertEquals(parent, done.path("sourceRunId").asText());
        // Non-executed control tasks return success in Airflow. They must not appear as engine work.
        upstream.taskOrigin = Instant.now();
        upstream.taskStates = Map.of("node_fingerprints", "success", "node_rates", "success",
                "node_activations", "success", "node_totals", "success");
        var timeline = get(path + "/timeline", aliceCookie);
        assertEquals(200, timeline.statusCode(), timeline.body());
        var visible = WorkspaceJson.tryParse(timeline.body()).path("tasks").valueStream()
                .map(t -> t.path("taskKey").asText()).sorted().toList();
        assertEquals(List.of("fingerprints", "rates"), visible);
        assertEquals(200, post(submit, aliceCookie, confirm).statusCode());
        var stored = repairRunSnapshot(release.id());
        assertEquals(2, stored.size());
        assertTrue(stored.contains(original));
        assertEquals(2, upstream.mutations.size(), "No clear, retry or duplicate dispatch");
        assertTrue(airflowConfs.isEmpty());
        assertTrue(tableChecks.isEmpty(), tableChecks::toString);
    }

    private List<String> repairRunSnapshot(String jobId)
    {
        return jdbi.withHandle(h -> h.createQuery("SELECT CAST(to_jsonb(r) AS TEXT) FROM ws_job_run r WHERE job_id=:id ORDER BY id")
                .bind("id", jobId).mapTo(String.class).list());
    }

    @Test
    void repairPreviewRejectsSuccessfulAndUndispatchedRunsBeforeReadingAirflow() throws Exception
    {
        var upstream = new GitReleaseUpstream();
        var release = publishDateJob(upstream, ZoneId.of("Asia/Shanghai"), List.of(dailyNode("samples")));
        tableChecks.clear();
        denyTableAccess = true;
        for (boolean loaded : List.of(false, true)) {
            upstream.loaded = loaded;
            var response = post(release.path() + "/run", aliceCookie, Map.of("businessDate", "2024-02-29"));
            assertEquals(200, response.statusCode(), response.body());
            var run = WorkspaceJson.tryParse(response.body());
            assertEquals(loaded ? "success" : "dispatch_rejected", run.at("/taskResults/0/airflowState").asText());
            upstream.polled = false;
            String path = "/ws/api/v1/runs/" + run.path("id").asText() + "/repair-preview";
            assertEquals(409, post(path, aliceCookie, Map.of("selectedKeys", List.of("samples"))).statusCode());
            assertFalse(upstream.polled);
        }
        assertTrue(upstream.taskReads.isEmpty());
        assertEquals(1, upstream.mutations.size());
        assertEquals(2, repairRunSnapshot(release.id()).size());
        assertTrue(tableChecks.isEmpty());
    }

    @Test
    void publishedGitDateAndTimezoneSurviveRemovingDatesFromTheNextDraft() throws Exception
    {
        var upstream = new GitReleaseUpstream();
        // These two zones are a full day apart, regardless of the test host's local time.
        var publishedZone = ZoneId.of("Pacific/Kiritimati");
        var release = publishDateJob(upstream, publishedZone);
        String job = release.path();
        String digest = release.digest();

        var edited = put(job, aliceCookie, Map.of("timezone", "Pacific/Honolulu",
                "tasks", List.of(Map.of("name", "下一版", "sql", "SELECT 1"))));
        assertEquals(200, edited.statusCode(), edited.body());
        JsonNode saved = WorkspaceJson.tryParse(get(job, aliceCookie).body());
        assertFalse(saved.has("businessDateOffsetDays"));
        assertEquals("Pacific/Honolulu", saved.path("timezone").asText());
        assertEquals(-1, saved.path("runBusinessDateOffsetDays").asInt());
        assertEquals(publishedZone.getId(), saved.path("runTimezone").asText());
        tableChecks.clear();
        denyTableAccess = true;
        String selected = "2024-02-29";
        var manual = post(job + "/run", aliceCookie, Map.of("businessDate", selected));
        assertEquals(200, manual.statusCode(), manual.body());
        assertEquals(selected, WorkspaceJson.tryParse(manual.body()).at("/taskResults/0/businessDate").asText());
        assertEquals(selected, upstream.triggers.getFirst().at("/conf/businessDate").asText());
        String legacyId = WorkspaceJson.tryParse(manual.body()).path("id").asText();
        assertEmptyTimeline(get("/ws/api/v1/runs/" + legacyId + "/timeline", aliceCookie));
        assertTrue(upstream.taskReads.isEmpty(), "Legacy task names cannot identify Airflow nodes");
        var earliest = LocalDate.now(publishedZone).minusDays(1);
        var automatic = post(job + "/run", aliceCookie, Map.of());
        var latest = LocalDate.now(publishedZone).minusDays(1);
        assertEquals(200, automatic.statusCode(), automatic.body());
        String day = WorkspaceJson.tryParse(automatic.body()).at("/taskResults/0/businessDate").asText();
        assertTrue(List.of(earliest.toString(), latest.toString()).contains(day), day);
        assertEquals(day, upstream.triggers.getLast().at("/conf/businessDate").asText());
        assertEquals(2, upstream.triggers.size());
        for (JsonNode trigger : upstream.triggers) {
            assertEquals(digest, trigger.at("/conf/payloadSha256").asText());
            assertFalse(trigger.path("conf").has("tasks"));
            assertFalse(trigger.toString().contains(TOKEN_PREFIX));
        }
        assertTrue(airflowConfs.isEmpty());
        assertTrue(tableChecks.isEmpty());
    }

    @Test
    void backfillRequiresRunAccessAndConfirmsThePreviewIdempotently() throws Exception
    {
        var upstream = new GitReleaseUpstream();
        var release = publishDateJob(upstream, ZoneId.of("Asia/Shanghai"));
        String path = release.path() + "/backfills";
        String preview = path + "/preview";
        tableChecks.clear();
        denyTableAccess = true;
        Map<String, Object> range = Map.of("from", "2024-02-28", "to", "2024-02-29", "failedOnly", false);
        var confirm = release.confirm(range, "2024-02-28", "2024-02-29");
        var grant = put("/ws/api/v1/acl/job/" + release.id(), aliceCookie,
                Map.of("entries", List.of(Map.of("granteeId", "runner", "permission", "VIEWER"))));
        assertEquals(200, grant.statusCode(), grant.body());
        String reader = loginCookie("runner");
        assertEquals(403, post(preview, reader, range).statusCode());
        assertEquals(403, post(path, reader, confirm).statusCode());
        assertEquals(404, get(path, otherTenantCookie).statusCode());
        assertEquals(404, post(preview, otherTenantCookie, range).statusCode());
        assertEquals(404, post(path, otherTenantCookie, confirm).statusCode());
        for (Map<String, Object> invalid : List.<Map<String, Object>>of(
                Map.of("from", "2024-01-01", "to", "2024-02-01", "failedOnly", false),
                Map.of("from", "2024-03-01", "to", "2024-02-29", "failedOnly", true),
                Map.of("from", "2024-02-28", "to", "2024-02-30", "failedOnly", false),
                Map.of("from", "2024-02-28", "to", "2024-02-29", "failedOnly", "true"),
                Map.of("from", "2024-02-28", "to", "2024-02-29", "failedOnly", false, "sql", "SELECT 1"))) {
            assertEquals(400, post(preview, aliceCookie, invalid).statusCode(), invalid::toString);
        }
        var full = backfillResponse(post(preview, aliceCookie, Map.of(
                "from", "2024-01-01", "to", "2024-01-31", "failedOnly", false)));
        assertEquals(31, full.path("days").size());
        var proposal = backfillResponse(post(preview, aliceCookie, range));
        assertEquals(release.id(), proposal.path("jobId").asText());
        assertEquals(release.approvalId(), proposal.path("approvalId").asText());
        assertEquals(release.digest(), proposal.path("payloadSha256").asText());
        assertEquals("Asia/Shanghai", proposal.path("timezone").asText());
        assertEquals(1, proposal.path("parallelism").asInt());
        assertFalse(proposal.hasNonNull("batchId"));
        assertBackfillDays(proposal, "READY", "READY");
        var stale = release.confirm(range, "2024-02-28", "2024-02-29");
        stale.put("payloadSha256", "0".repeat(64));
        var conflict = post(path, aliceCookie, stale);
        assertEquals(409, conflict.statusCode(), conflict.body());
        assertEquals("BACKFILL_RELEASE_CHANGED", WorkspaceJson.tryParse(conflict.body()).path("code").asText());
        var invalidKey = release.confirm(range, "2024-02-28", "2024-02-29");
        invalidKey.put("requestKey", "bad-request-key");
        assertEquals(400, post(path, aliceCookie, invalidKey).statusCode());
        var missingDays = release.confirm(range);
        missingDays.remove("previewReadyDates");
        assertEquals(400, post(path, aliceCookie, missingDays).statusCode());
        assertEquals(400, post(path, aliceCookie, release.confirm(range, "2024-02-29", "2024-02-28")).statusCode());
        // A second client saw no ready days. Confirmation must not silently add newly eligible days.
        var outdated = post(path, aliceCookie, release.confirm(range));
        assertEquals(409, outdated.statusCode(), outdated.body());
        assertEquals("BACKFILL_PREVIEW_CHANGED", WorkspaceJson.tryParse(outdated.body()).path("code").asText());
        assertTrue(backfillResponse(get(path, reader)).path("batches").isEmpty());
        assertTrue(WorkspaceJson.tryParse(get(release.path() + "/runs", aliceCookie).body()).path("runs").isEmpty());

        // A duplicated confirmation through two HTTP requests must allocate the same run IDs.
        JsonNode queued;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> post(path, aliceCookie, confirm));
            var second = pool.submit(() -> post(path, aliceCookie, confirm));
            queued = backfillResponse(first.get());
            var replay = backfillResponse(second.get());
            assertFalse(queued.path("batchId").asText().isBlank());
            assertEquals(queued.get("batchId"), replay.get("batchId"));
            assertEquals(queued.get("days"), replay.get("days"));
        }
        assertBackfillDays(queued, "QUEUED", "QUEUED");
        for (JsonNode day : queued.path("days")) assertFalse(day.path("runId").asText().isBlank());
        var manual = post(release.path() + "/run", aliceCookie, Map.of("businessDate", "2024-02-29"));
        assertEquals(409, manual.statusCode(), manual.body());
        assertEquals("JOB_DATE_IN_PROGRESS", WorkspaceJson.tryParse(manual.body()).path("code").asText());
        assertEquals(400, post(release.path() + "/run", aliceCookie, Map.of("triggerType", "BACKFILL")).statusCode());
        // Conversely, a request based on the original two ready days has also become stale.
        var raced = post(path, aliceCookie, release.confirm(range, "2024-02-28", "2024-02-29"));
        assertEquals(409, raced.statusCode(), raced.body());
        assertEquals("BACKFILL_PREVIEW_CHANGED", WorkspaceJson.tryParse(raced.body()).path("code").asText());
        var overlap = backfillResponse(post(path, aliceCookie, release.confirm(range)));
        assertBackfillDays(overlap, "IN_PROGRESS", "IN_PROGRESS");
        assertFalse(overlap.hasNonNull("batchId"));
        var changed = new LinkedHashMap<>(confirm);
        changed.put("failedOnly", true);
        var duplicate = post(path, aliceCookie, changed);
        assertEquals(409, duplicate.statusCode(), duplicate.body());
        assertEquals("BACKFILL_REQUEST_CONFLICT", WorkspaceJson.tryParse(duplicate.body()).path("code").asText());
        var batches = backfillResponse(get(path, reader)).path("batches");
        assertEquals(1, batches.size());
        assertEquals(queued.get("batchId"), batches.get(0).get("batchId"));
        assertBackfillDays(batches.get(0), "QUEUED", "QUEUED");
        assertEquals(2, WorkspaceJson.tryParse(get(release.path() + "/runs", aliceCookie).body()).path("runs").size());
        assertTrue(upstream.triggers.isEmpty());
        assertTrue(tableChecks.isEmpty());
    }

    @Test
    void failedOnlyBackfillRequiresAnAirflowFailureRatherThanARejectedDispatch() throws Exception
    {
        var upstream = new GitReleaseUpstream();
        var release = publishDateJob(upstream, ZoneId.of("Asia/Shanghai"));
        String run = release.path() + "/run";
        String path = release.path() + "/backfills";
        Map<String, Object> range = Map.of("from", "2024-02-28", "to", "2024-02-29", "failedOnly", true);
        tableChecks.clear();
        denyTableAccess = true;

        upstream.loaded = false;
        var rejected = post(run, aliceCookie, Map.of("businessDate", "2024-02-28"));
        assertEquals(200, rejected.statusCode(), rejected.body());
        var local = WorkspaceJson.tryParse(rejected.body());
        assertEquals("FAILED", local.path("status").asText());
        assertEquals("dispatch_rejected", local.at("/taskResults/0/airflowState").asText());
        assertTrue(upstream.triggers.isEmpty(), "An unloaded DAG must fail before submission");

        upstream.loaded = true;
        upstream.failedDate = "2024-02-29";
        var failed = post(run, aliceCookie, Map.of("businessDate", upstream.failedDate));
        assertEquals(200, failed.statusCode(), failed.body());
        var remote = WorkspaceJson.tryParse(failed.body());
        assertEquals("FAILED", remote.path("status").asText());
        assertEquals("failed", remote.at("/taskResults/0/airflowState").asText());
        String version = jdbi.withHandle(h -> h.createQuery("""
                        SELECT CAST(task_results_json AS jsonb)->0->>'bundleVersion' FROM ws_job_run WHERE id=:id
                        """).bind("id", remote.path("id").asText()).mapTo(String.class).one());
        assertEquals(GitReleaseUpstream.MERGE, version);
        assertBackfillDays(backfillResponse(post(path + "/preview", aliceCookie, range)), "NOT_FAILED", "READY");

        // Older versions recorded pre-POST failures as "failed" with an error but no Airflow receipt.
        int updated = jdbi.withHandle(h -> h.execute("""
                UPDATE ws_job_run SET task_results_json=CAST(
                    jsonb_set(CAST(task_results_json AS jsonb), '{0,airflowState}', '"failed"') AS TEXT)
                WHERE id=? AND NULLIF(CAST(task_results_json AS jsonb)->0->>'error','') IS NOT NULL
                    AND CAST(task_results_json AS jsonb)->0->'bundleVersion' IS NULL
                """, local.path("id").asText()));
        assertEquals(1, updated);
        assertBackfillDays(backfillResponse(post(path + "/preview", aliceCookie, range)), "NOT_FAILED", "READY");
        var retry = backfillResponse(post(path, aliceCookie, release.confirm(range, upstream.failedDate)));
        assertBackfillDays(retry, "NOT_FAILED", "QUEUED");
        assertFalse(retry.at("/days/0").hasNonNull("runId"));
        assertEquals(1, upstream.triggers.size());
        assertTrue(tableChecks.isEmpty());
    }

    @Test
    void gitRunUsesTheVersionAtDispatchForImmediateAndLaterReads() throws Exception
    {
        var upstream = new GitReleaseUpstream();
        var release = publishDateJob(upstream, ZoneId.of("Asia/Shanghai"));
        // Another file changed after approval, but this DAG still has the approved payload digest.
        upstream.loadedVersion = "4".repeat(40);
        upstream.polledVersion = GitReleaseUpstream.MERGE;
        String day = "2024-02-29";
        var response = post(release.path() + "/run", aliceCookie, Map.of("businessDate", day));
        assertEquals(200, response.statusCode(), response.body());
        var run = WorkspaceJson.tryParse(response.body());
        String id = run.path("id").asText();
        assertTrue(upstream.polled);
        assertEquals("RUNNING", run.path("status").asText(), response.body());
        assertEquals("queued", run.at("/taskResults/0/airflowState").asText());
        assertEquals(upstream.loadedVersion, upstream.triggers.getFirst().path("bundle_version").asText());
        String pinned = jdbi.withHandle(h -> h.createQuery("""
                SELECT CAST(task_results_json AS jsonb)->0->>'bundleVersion' FROM ws_job_run WHERE id=:id
                """).bind("id", id).mapTo(String.class).one());
        assertEquals(upstream.loadedVersion, pinned);
        upstream.loaded = false;
        upstream.failedDate = day;
        jdbi.useHandle(h -> h.execute("UPDATE ws_job_run SET started_at=NOW()-INTERVAL '1 minute' WHERE id=?", id));
        int reads = upstream.dagReads;
        gitReleases.refresh();
        String path = "/ws/api/v1/runs/" + id;
        assertEquals("RUNNING", WorkspaceJson.tryParse(get(path, aliceCookie).body()).path("status").asText());
        upstream.polledVersion = pinned;
        gitReleases.refresh();
        assertEquals("FAILED", WorkspaceJson.tryParse(get(path, aliceCookie).body()).path("status").asText());
        assertEquals(reads, upstream.dagReads);
        assertEquals(1, upstream.triggers.size());
    }

    @Test
    void manualAirflowConflictBlocksBackfillUntilTheOriginalRunIsReconciled() throws Exception
    {
        var upstream = new GitReleaseUpstream();
        var release = publishDateJob(upstream, ZoneId.of("Asia/Shanghai"));
        String day = "2024-02-29";
        String preview = release.path() + "/backfills/preview";
        Map<String, Object> range = Map.of("from", "2024-02-28", "to", day, "failedOnly", true);
        tableChecks.clear();
        denyTableAccess = true;
        upstream.runConflict = true;
        var response = post(release.path() + "/run", aliceCookie, Map.of("businessDate", day));
        assertEquals(200, response.statusCode(), response.body());
        var run = WorkspaceJson.tryParse(response.body());
        String id = run.path("id").asText();
        assertEquals("RUNNING", run.path("status").asText());
        assertEquals("unknown", run.at("/taskResults/0/airflowState").asText());
        assertEquals("uqp_" + id, upstream.triggers.getFirst().path("dag_run_id").asText());
        assertBackfillDays(backfillResponse(post(preview, aliceCookie, range)), "NOT_FAILED", "IN_PROGRESS");
        assertEquals(409, post(release.path() + "/run", aliceCookie, Map.of("businessDate", day)).statusCode());

        upstream.runConflict = false;
        upstream.failedDate = day;
        jdbi.useHandle(h -> h.execute("UPDATE ws_job_run SET started_at=NOW()-INTERVAL '1 minute' WHERE id=?", id));
        gitReleases.refresh();
        gitReleases.refresh();
        assertTrue(upstream.polled);
        assertEquals(1, upstream.triggers.size(), "A conflict must only be reconciled by GET");
        var reconciled = WorkspaceJson.tryParse(get("/ws/api/v1/runs/" + id, aliceCookie).body());
        assertEquals("FAILED", reconciled.path("status").asText());
        assertEquals("failed", reconciled.at("/taskResults/0/airflowState").asText());
        assertBackfillDays(backfillResponse(post(preview, aliceCookie, range)), "NOT_FAILED", "READY");
        assertTrue(tableChecks.isEmpty());
    }

    @Test
    void backfillReconcilesAnUncertainPostBeforeStartingTheNextDayAndRetriesOnlyFailures() throws Exception
    {
        var upstream = new GitReleaseUpstream();
        var release = publishDateJob(upstream, ZoneId.of("Asia/Shanghai"));
        String path = release.path() + "/backfills";
        tableChecks.clear();
        denyTableAccess = true;
        Map<String, Object> range = Map.of("from", "2024-02-28", "to", "2024-02-29", "failedOnly", false);
        var confirm = release.confirm(range, "2024-02-28", "2024-02-29");
        var queued = backfillResponse(post(path, aliceCookie, confirm));
        String firstId = queued.at("/days/0/runId").asText();
        String secondId = queued.at("/days/1/runId").asText();
        upstream.loseResponse = true;
        upstream.pending = true;
        gitReleases.refresh();
        assertEquals(1, upstream.triggers.size());
        assertEquals("uqp_" + firstId, upstream.triggers.getFirst().path("dag_run_id").asText());
        assertEquals("2024-02-28", upstream.triggers.getFirst().at("/conf/businessDate").asText());
        upstream.loseResponse = false;
        jdbi.useHandle(h -> h.execute("UPDATE ws_job_run SET started_at=NOW()-INTERVAL '1 minute' WHERE id=?", firstId));
        gitReleases.refresh();
        assertTrue(upstream.polled);
        assertEquals(1, upstream.triggers.size(), "The original run still owns this job's only slot");
        assertBackfillDays(backfillResponse(get(path, aliceCookie)).at("/batches/0"), "RUNNING", "QUEUED");

        upstream.pending = false;
        upstream.failedDate = "2024-02-29";
        upstream.polledVersion = GitReleaseUpstream.HEAD;
        gitReleases.refresh();
        assertEquals(1, upstream.triggers.size(), "A mismatched success must not release the next day");
        assertBackfillDays(backfillResponse(get(path, aliceCookie)).at("/batches/0"), "RUNNING", "QUEUED");
        upstream.polledVersion = null;
        gitReleases.refresh();
        assertEquals(2, upstream.triggers.size());
        assertEquals("uqp_" + secondId, upstream.triggers.getLast().path("dag_run_id").asText());
        assertEquals("2024-02-29", upstream.triggers.getLast().at("/conf/businessDate").asText());
        var replay = backfillResponse(post(path, aliceCookie, confirm));
        assertEquals(queued.get("batchId"), replay.get("batchId"));
        assertBackfillDays(replay, "SUCCEEDED", "FAILED");
        var retry = new LinkedHashMap<>(range);
        retry.put("failedOnly", true);
        assertBackfillDays(backfillResponse(post(path + "/preview", aliceCookie, retry)), "NOT_FAILED", "READY");
        // Reproduce a backwards wall-clock step between two accepted batches without changing the host clock.
        assertEquals(2, (int) jdbi.withHandle(h -> h.execute("""
                UPDATE ws_job_run SET task_results_json=CAST(jsonb_set(CAST(task_results_json AS jsonb),
                    '{0,queuedAt}', to_jsonb(CAST(EXTRACT(EPOCH FROM (clock_timestamp()+INTERVAL '1 hour')) * 1000000 AS BIGINT))) AS text)
                WHERE id IN (?, ?)
                """, firstId, secondId)));
        var repair = backfillResponse(post(path, aliceCookie, release.confirm(retry, "2024-02-29")));
        assertBackfillDays(repair, "NOT_FAILED", "QUEUED");
        assertFalse(repair.at("/days/0").hasNonNull("runId"));
        String retryId = repair.at("/days/1/runId").asText();
        assertFalse(retryId.isBlank() || retryId.equals(secondId));
        upstream.failedDate = null;
        gitReleases.refresh();
        assertEquals(3, upstream.triggers.size());
        assertEquals("uqp_" + retryId, upstream.triggers.getLast().path("dag_run_id").asText());
        assertEquals("2024-02-29", upstream.triggers.getLast().at("/conf/businessDate").asText());
        var batches = backfillResponse(get(path, aliceCookie)).path("batches");
        assertEquals(2, batches.size());
        assertEquals(repair.get("batchId"), batches.get(0).get("batchId"), batches::toString);
        assertEquals(queued.get("batchId"), batches.get(1).get("batchId"), batches::toString);
        assertBackfillDays(batches.get(0), "NOT_FAILED", "SUCCEEDED");
        assertBackfillDays(batches.get(1), "SUCCEEDED", "FAILED");
        assertBackfillDays(backfillResponse(post(path + "/preview", aliceCookie, retry)), "NOT_FAILED", "NOT_FAILED");
        for (var trigger : upstream.triggers) {
            assertEquals(release.approvalId(), trigger.at("/conf/approvalId").asText());
            assertEquals(release.digest(), trigger.at("/conf/payloadSha256").asText());
            assertFalse(trigger.path("conf").has("tasks"));
            assertFalse(trigger.toString().contains(TOKEN_PREFIX));
        }
        assertTrue(airflowConfs.isEmpty());
        assertTrue(tableChecks.isEmpty());
    }

    @Test
    void queuedBackfillNeverDispatchesAfterItsReleaseBindingWasRemoved() throws Exception
    {
        var upstream = new GitReleaseUpstream();
        var release = publishDateJob(upstream, ZoneId.of("Asia/Shanghai"));
        String path = release.path() + "/backfills";
        var confirm = release.confirm(Map.of("from", "2024-02-29", "to", "2024-02-29", "failedOnly", false), "2024-02-29");
        var queued = backfillResponse(post(path, aliceCookie, confirm));
        assertEquals(1, queued.path("days").size());
        String runId = queued.at("/days/0/runId").asText();
        jdbi.useHandle(h -> h.execute("UPDATE ws_job SET approved_approval_id=NULL,approved_payload_sha256=NULL WHERE id=?", release.id()));
        gitReleases.refresh();
        var run = WorkspaceJson.tryParse(get("/ws/api/v1/runs/" + runId, aliceCookie).body());
        assertEquals("FAILED", run.path("status").asText(), run::toString);
        assertEquals("release_changed", run.at("/taskResults/0/airflowState").asText());
        assertTrue(upstream.triggers.isEmpty());
    }

    private static JsonNode backfillResponse(HttpResponse<String> response)
    {
        assertEquals(200, response.statusCode(), response.body());
        var result = WorkspaceJson.tryParse(response.body());
        for (String key : List.of("requestKey", "sql", "tasks", "bearerToken", "sessionCookie")) {
            assertTrue(result.findValues(key).isEmpty(), key);
        }
        assertFalse(response.body().contains("fold_fingerprint"));
        return result;
    }

    private static void assertBackfillDays(JsonNode batch, String first, String second)
    {
        assertEquals(2, batch.path("days").size(), batch::toString);
        assertEquals("2024-02-28", batch.at("/days/0/businessDate").asText());
        assertEquals("2024-02-29", batch.at("/days/1/businessDate").asText());
        assertEquals(first, batch.at("/days/0/status").asText());
        assertEquals(second, batch.at("/days/1/status").asText());
    }

    @Test
    void gitReleaseRequiresReviewedMergeAndLoadedAirflowBundleBeforeTrigger()
            throws Exception
    {
        GitReleaseUpstream upstream = new GitReleaseUpstream();
        enableGitReleases(upstream);
        String sql = "INSERT INTO lake.sales.orders_daily SELECT id FROM lake.sales.orders";
        String jobId = createGitJob(sql);
        String runPath = "/ws/api/v1/jobs/" + jobId + "/run";
        HttpResponse<String> choices = get("/ws/api/v1/etl/repositories?jobId=" + jobId, aliceCookie);
        assertEquals(200, choices.statusCode(), choices.body());
        JsonNode repo = WorkspaceJson.tryParse(choices.body()).at("/repositories/0");
        assertEquals("sales", repo.path("id").asText());
        assertEquals("dags", repo.path("root").asText());
        assertEquals("lead", repo.at("/reviewers/0").asText());
        assertFalse(choices.body().contains("mock-airflow"));

        JsonNode approval = submitGitRelease(jobId, repo.path("id").asText(), 201);
        assertEquals(List.of(new TableCheck("Bearer " + TOKEN_PREFIX + "alice", sql)), tableChecks);
        String approvalId = approval.path("id").asText();
        String approvalPath = "/ws/api/v1/approvals/" + approvalId;
        String digest = approval.path("payloadSha256").asText();
        String dagId = approval.at("/result/dagId").asText();
        String path = "dags/orders/" + dagId + ".py";
        assertFalse(dagId.isBlank());
        assertTrue(digest.matches("[0-9a-f]{64}"));
        assertEquals("REVIEWING", approval.at("/result/phase").asText());
        assertEquals(path, approval.at("/result/path").asText());
        assertEquals(upstream.reviewUrl, approval.at("/result/reviewUrl").asText());
        assertEquals(GitReleaseUpstream.HEAD, approval.at("/result/commitSha").asText());
        assertEquals(1, upstream.submissions.size());
        SubmittedDag submitted = upstream.submissions.getFirst();
        assertEquals("42", submitted.project());
        assertEquals("main", submitted.targetBranch());
        assertEquals("uqp/" + approvalId, submitted.branch());
        assertEquals(path, submitted.path());
        assertTrue(submitted.content().contains("uqp-sha256:" + digest));
        assertFalse(submitted.content().contains(TOKEN_PREFIX));
        // The configured reviewer group includes the requester. Only independent reviewers may be notified.
        assertEquals("alice", submitted.requester());
        assertEquals(List.of("lead"), submitted.reviewers());

        mockUpstream.createContext("/api/v2/dags/", ex -> upstream.airflow(ex, dagId, digest));
        HttpResponse<String> ordinary = post(approvalPath + "/approve", leadCookie, Map.of("comment", "同意"));
        assertTrue(Set.of(403, 409).contains(ordinary.statusCode()), ordinary.body());
        assertGitPhase(approvalPath, "REVIEWING");
        assertEquals(0, upstream.dagReads);
        assertEquals(403, post(runPath, aliceCookie, Map.of()).statusCode());

        upstream.approver = "alice";
        JsonNode selfReviewed = assertGitPhase(approvalPath, "REVIEWING");
        assertEquals("GIT_PENDING", selfReviewed.path("status").asText());
        assertEquals(0, upstream.dagReads);

        upstream.approver = "lead";
        assertGitPhase(approvalPath, "WAITING_AIRFLOW");
        assertTrue(upstream.dagReads > 0);
        assertEquals(403, post(runPath, aliceCookie, Map.of()).statusCode());
        assertTrue(upstream.triggers.isEmpty());
        assertTrue(airflowConfs.isEmpty());

        upstream.loaded = true;
        JsonNode published = assertGitPhase(approvalPath, "PUBLISHED");
        assertEquals("EXECUTED", published.path("status").asText());
        assertEquals("lead", published.path("approverAccount").asText());
        // Editing the next draft cannot modify what Airflow runs, even when the new SQL would be denied.
        HttpResponse<String> edit = put("/ws/api/v1/jobs/" + jobId, aliceCookie, Map.of(
                "tasks", List.of(Map.of("sql", "SELECT 123", "engine", "TRINO", "readOnly", true))));
        assertEquals(200, edit.statusCode(), edit.body());
        assertEquals(approvalId, WorkspaceJson.tryParse(edit.body()).path("approvedApprovalId").asText());
        assertEquals(1, upstream.submissions.size());
        assertTrue(upstream.triggers.isEmpty());
        tableChecks.clear();
        denyTableAccess = true;
        HttpResponse<String> run = post(runPath, aliceCookie, Map.of());
        assertEquals(200, run.statusCode(), run.body());
        JsonNode result = WorkspaceJson.tryParse(run.body());
        assertEquals("SUCCEEDED", result.path("status").asText(), run.body());
        assertTrue(tableChecks.isEmpty(), tableChecks::toString);
        assertTrue(airflowConfs.isEmpty(), "A Git release must not fall back to the shared runner");
        assertEquals(1, upstream.triggers.size());
        JsonNode request = upstream.triggers.getFirst();
        assertEquals(WorkspaceJson.MAPPER.valueToTree(Map.of(
                "runId", result.path("id").asText(), "approvalId", approvalId, "payloadSha256", digest)), request.path("conf"));
        assertFalse(request.toString().contains(sql));
        assertFalse(request.toString().contains(TOKEN_PREFIX));
        assertFalse(request.toString().contains(aliceCookie.split("=", 2)[1]));
        assertTrue(upstream.polled);

        // The scheduler accepted a second run but the caller lost the POST response.
        upstream.polled = false;
        upstream.loseResponse = true;
        HttpResponse<String> delayed = post(runPath, aliceCookie, Map.of());
        assertEquals(200, delayed.statusCode(), delayed.body());
        JsonNode pending = WorkspaceJson.tryParse(delayed.body());
        assertEquals("RUNNING", pending.path("status").asText());
        assertFalse(upstream.polled);
        String id = pending.path("id").asText();
        jdbi.useHandle(h -> h.createUpdate("UPDATE ws_job_run SET started_at=NOW()-INTERVAL '1 minute' WHERE id=:id")
                .bind("id", id).execute());
        gitReleases.refresh();
        gitReleases.refresh();
        assertTrue(upstream.polled);
        assertEquals(2, upstream.triggers.size(), "No repeated POST during reconciliation");
        String state = jdbi.withHandle(h -> h.createQuery("SELECT status FROM ws_job_run WHERE id=:id")
                .bind("id", id).mapTo(String.class).one());
        assertEquals("SUCCEEDED", state);
        assertTrue(tableChecks.isEmpty(), tableChecks::toString);
    }

    private JsonNode assertGitPhase(String approvalPath, String phase)
            throws Exception
    {
        HttpResponse<String> synced = post(approvalPath + "/sync", aliceCookie, Map.of());
        assertEquals(200, synced.statusCode(), synced.body());
        JsonNode approval = WorkspaceJson.tryParse(synced.body());
        assertEquals(approvalPath, "/ws/api/v1/approvals/" + approval.path("id").asText());
        assertEquals(phase, approval.at("/result/phase").asText(), synced.body());
        return approval;
    }

    private record SubmittedDag(String project, String targetBranch, String branch, String path, String content,
            List<String> reviewers, String requester) {}

    private final class GitReleaseUpstream implements GitReviewAdapter
    {
        private static final String HEAD = "2".repeat(40);
        private static final String MERGE = "3".repeat(40);
        private final String reviewUrl = "https://git.example.test/sales/dags/reviews/7";
        private final List<SubmittedDag> submissions = new CopyOnWriteArrayList<>();
        private final List<JsonNode> triggers = new CopyOnWriteArrayList<>();
        private final List<String> taskReads = new CopyOnWriteArrayList<>();
        private final List<String> mutations = new CopyOnWriteArrayList<>();
        private volatile Map<String, String> taskStates = Map.of();
        private volatile Instant taskOrigin;
        private volatile Runnable onTaskRead = () -> {};
        private volatile boolean failCommit;
        private volatile boolean loseResponse;
        private volatile boolean runConflict;
        private volatile boolean pending;
        private volatile String loadedVersion = MERGE;
        private volatile String polledVersion;
        private volatile String failedDate;
        private volatile String failedRunId;
        private volatile String approver;
        private volatile boolean loaded;
        private volatile int dagReads;
        private volatile boolean polled;

        @Override
        public Review submit(String project, String targetBranch, String branch, String path, String content,
                String title, List<String> reviewers, String requester)
        {
            submissions.add(new SubmittedDag(project, targetBranch, branch, path, content, List.copyOf(reviewers), requester));
            if (failCommit) {
                throw new WorkspaceApiException(503, "GIT_UNAVAILABLE", "模拟提交失败");
            }
            return new Review(HEAD, 7, reviewUrl);
        }

        @Override
        public Decision inspect(String project, String targetBranch, String branch, String path, String content,
                Review review, List<String> reviewers, String requester)
        {
            SubmittedDag inspected = new SubmittedDag(project, targetBranch, branch, path, content, reviewers, requester);
            if (!submissions.getFirst().equals(inspected) || !new Review(HEAD, 7, reviewUrl).equals(review)) {
                throw new WorkspaceApiException(409, "REVIEW_CHANGED", "审核版本与提交版本不同");
            }
            return approver == null ? new Decision("REVIEWING", "", "") : new Decision("MERGED", MERGE, approver);
        }

        private void airflow(HttpExchange ex, String dagId, String digest)
                throws IOException
        {
            if (!"GET".equals(ex.getRequestMethod())) mutations.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath());
            if (!"Bearer mock-airflow".equals(ex.getRequestHeaders().getFirst("Authorization")) ||
                    ex.getRequestHeaders().containsKey("Cookie")) {
                reply(ex, 401, "{}");
                return;
            }
            String dag = "/api/v2/dags/" + dagId;
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            if ("GET".equals(method) && path.equals(dag)) {
                dagReads++;
                if (!loaded) {
                    reply(ex, 404, "{}");
                    return;
                }
                reply(ex, 200, WorkspaceJson.write(Map.of(
                        "dag_id", dagId, "bundle_name", "sales-bundle", "bundle_version", loadedVersion,
                        "is_paused", false, "is_stale", false, "has_import_errors", false,
                        "tags", List.of(Map.of("name", "uqp-sha256:" + digest, "dag_id", dagId)))));
                return;
            }
            if ("GET".equals(method) && path.endsWith("/taskInstances")) {
                taskReads.add(ex.getRequestURI().getRawQuery());
                if (triggers.isEmpty() || taskOrigin == null) {
                    reply(ex, 404, "{}");
                    return;
                }
                String run = triggers.getLast().path("dag_run_id").asText();
                if (!path.equals(dag + "/dagRuns/" + run + "/taskInstances")) {
                    reply(ex, 404, "{}");
                    return;
                }
                onTaskRead.run();
                var instances = taskStates.isEmpty() ? List.of(
                        instance(dagId, run, "node_samples", 1, 1),
                        instance(dagId, run, "node_rollup", 4, 2),
                        instance(dagId, run, "node_next_draft", 5, 1),
                        instance(dagId, run, "samples", 6, 1))
                        : taskStates.keySet().stream().map(key -> instance(dagId, run, key, 1, 1)).toList();
                reply(ex, 200, WorkspaceJson.write(Map.of("task_instances", instances, "total_entries", instances.size())));
                return;
            }
            if ("POST".equals(method) && path.equals(dag + "/dagRuns")) {
                triggers.add(WorkspaceJson.MAPPER.readTree(ex.getRequestBody()));
                if (loseResponse || runConflict) {
                    reply(ex, runConflict ? 409 : 503, "{}");
                    return;
                }
            }
            else if ("GET".equals(method) && !triggers.isEmpty() &&
                    path.equals(dag + "/dagRuns/" + triggers.getLast().path("dag_run_id").asText())) {
                polled = true;
            }
            else {
                reply(ex, 404, "{}");
                return;
            }
            String state = !polled || pending ? "queued" : "success";
            if (failedDate != null && failedDate.equals(triggers.getLast().at("/conf/businessDate").asText())
                    && (failedRunId == null || failedRunId.equals(triggers.getLast().path("dag_run_id").asText()))) {
                state = "failed";
            }
            String version = "GET".equals(method) && polledVersion != null
                    ? polledVersion : triggers.getLast().path("bundle_version").asText();
            reply(ex, 200, WorkspaceJson.write(Map.of(
                    "dag_id", dagId, "dag_run_id", triggers.getLast().path("dag_run_id").asText(),
                    "bundle_version", version, "state", state)));
        }

        private JsonNode instance(String dagId, String runId, String taskId, int offsetSeconds, int attempt)
        {
            Instant start = taskOrigin.plusSeconds(offsetSeconds);
            return WorkspaceJson.MAPPER.createObjectNode()
                    .put("dag_id", dagId).put("dag_run_id", runId).put("task_id", taskId).put("map_index", -1)
                    .put("state", taskStates.getOrDefault(taskId, "success")).put("try_number", attempt)
                    .put("queued_when", start.minusMillis(500).toString()).put("start_date", start.toString())
                    .put("end_date", start.plusMillis(1250).toString()).put("duration", 1.25)
                    .put("rendered_fields", "SELECT private_sql").put("note", "private_log")
                    .put("executor_config", "private_credentials");
        }
    }

    private String loginCookie(String account)
            throws Exception
    {
        HttpResponse<String> r = post("/ws/api/v1/session", null, Map.of("token", TOKEN_PREFIX + account));
        assertEquals(200, r.statusCode());
        return r.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
    }

    private HttpResponse<String> runnerPost(String path, Object body) throws Exception
    {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/ws/api/v1/internal/etl/" + path))
                .header("Authorization", "Bearer " + runnerToken)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(WorkspaceJson.write(body))).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    void scheduledRunWithoutQualityChecksIsRegisteredOnceAndReconciledInRunHistory() throws Exception
    {
        var upstream = new GitReleaseUpstream();
        var release = publishDateJob(upstream, ZoneId.of("Asia/Shanghai"), List.of(dailyNode("fingerprints")));
        String dag = EtlRelease.gitDagId("sales", release.id());
        String source = "scheduled__2024-02-29T22:00:00+00:00";
        String runsPath = "/api/v2/dags/" + dag + "/dagRuns/";
        var remote = WorkspaceJson.MAPPER.createObjectNode().put("dag_id", dag).put("dag_run_id", source)
                .put("run_type", "manual").put("triggered_by", "timetable").put("state", "running")
                .put("bundle_version", GitReleaseUpstream.MERGE).putNull("conf")
                .put("start_date", "2024-02-29T22:00:03Z").put("data_interval_end", "2024-02-29T22:00:00Z");
        remote.putArray("dag_versions").addObject().put("dag_id", dag).put("bundle_name", "sales-bundle")
                .put("bundle_version", GitReleaseUpstream.MERGE);
        var airflowResponse = new java.util.concurrent.atomic.AtomicReference<>(remote.toString());
        var calls = new CopyOnWriteArrayList<String>();
        mockUpstream.createContext(runsPath, ex -> {
            calls.add(ex.getRequestMethod() + " " + ex.getRequestURI().getPath());
            var body = airflowResponse.get();
            String expected = runsPath + WorkspaceJson.tryParse(body).path("dag_run_id").asText();
            if (!"GET".equals(ex.getRequestMethod()) || !expected.equals(ex.getRequestURI().getPath())
                    || !"Bearer mock-airflow".equals(ex.getRequestHeaders().getFirst("Authorization"))
                    || ex.getRequestHeaders().containsKey("Cookie")) {
                reply(ex, 401, "{}");
                return;
            }
            reply(ex, 200, body);
        });

        tableChecks.clear();
        denyTableAccess = true;
        String route = "scheduled/runs";
        var request = WorkspaceJson.MAPPER.createObjectNode()
                .put("tenant", "sales").put("servicePrincipalClientId", "sa-sales-etl")
                .put("jobId", release.id()).put("approvalId", release.approvalId())
                .put("payloadSha256", release.digest()).put("sourceRunId", source);
        int reads = upstream.dagReads;
        assertEquals(403, post("/ws/api/v1/internal/etl/" + route, null, request).statusCode());
        assertEquals(403, post("/ws/api/v1/internal/etl/" + route, aliceCookie, request).statusCode());
        assertEquals(403, runnerPost(route, request.deepCopy().put("tenant", "finance")).statusCode());
        assertEquals(403, runnerPost(route, request.deepCopy().put("servicePrincipalClientId", "another")).statusCode());
        for (String field : List.of("sql", "taskKey", "businessDate", "state", "runId")) {
            assertEquals(400, runnerPost(route, request.deepCopy().put(field, "forged")).statusCode(), field);
        }
        assertEquals(400, runnerPost(route, request.deepCopy().without("approvalId")).statusCode());
        assertEquals(409, runnerPost(route, request.deepCopy().put("payloadSha256", "0".repeat(64))).statusCode());
        assertEquals(reads, upstream.dagReads);
        assertTrue(calls.isEmpty());

        // A scheduler-looking ID alone cannot turn a manual Airflow run into a periodic run.
        assertEquals(409, runnerPost(route, request).statusCode());
        assertTrue(repairRunSnapshot(release.id()).isEmpty());
        airflowResponse.set(remote.put("run_type", "scheduled").toString());
        var first = runnerPost(route, request);
        assertEquals(200, first.statusCode(), first.body());
        var result = WorkspaceJson.tryParse(first.body());
        assertEquals(1, result.size());
        String id = result.path("runId").asText();
        assertTrue(id.matches("run-[a-f0-9]{36}"), first.body());
        var replay = runnerPost(route, request);
        assertEquals(200, replay.statusCode(), replay.body());
        assertEquals(result, WorkspaceJson.tryParse(replay.body()));
        assertEquals(1, repairRunSnapshot(release.id()).size());
        assertEquals("RUNNING", WorkspaceJson.tryParse(get("/ws/api/v1/runs/" + id, aliceCookie).body()).path("status").asText());

        airflowResponse.set(remote.put("state", "failed").toString());
        assertEquals(409, runnerPost(route, request).statusCode(), "A terminal run requires its actual Airflow end time");
        airflowResponse.set(remote.put("end_date", "2024-02-29T22:00:02Z").toString());
        assertEquals(409, runnerPost(route, request).statusCode(), "An end time before the start is invalid");
        airflowResponse.set(remote.put("end_date", "2024-02-29T22:01:03Z").toString());
        for (int i = 0; i < 2; i++) {
            var terminal = runnerPost(route, request);
            assertEquals(200, terminal.statusCode(), terminal.body());
            assertEquals(result, WorkspaceJson.tryParse(terminal.body()));
        }
        airflowResponse.set(remote.put("state", "success").toString());
        assertEquals(409, runnerPost(route, request).statusCode(), "A repeated callback must not reverse a terminal state");
        var history = get("/ws/api/v1/runs?jobId=" + release.id(), aliceCookie);
        assertEquals(200, history.statusCode(), history.body());
        var rows = WorkspaceJson.tryParse(history.body()).path("runs");
        assertEquals(1, rows.size());
        assertEquals(id, rows.at("/0/id").asText());
        assertEquals("SCHEDULED", rows.at("/0/triggerType").asText());
        assertEquals("FAILED", rows.at("/0/status").asText());
        assertEquals("2024-02-29", rows.at("/0/taskResults/0/businessDate").asText());
        assertEquals("failed", rows.at("/0/taskResults/0/airflowState").asText());
        assertEquals(404, get("/ws/api/v1/runs/" + id, otherTenantCookie).statusCode());
        assertEquals(60_000, rows.at("/0/durationMs").asLong());

        // A short-lived DAG can finish before the first callback reaches Workspace.
        for (String state : List.of("success", "failed")) {
            String day = state.equals("success") ? "2024-03-01" : "2024-03-02";
            String shortRun = "scheduled__" + day + "T22:00:00+00:00";
            airflowResponse.set(remote.put("dag_run_id", shortRun).put("state", state)
                    .put("data_interval_end", day + "T22:00:00Z").put("start_date", day + "T22:00:01Z")
                    .put("end_date", day + "T22:00:04Z").toString());
            var callback = runnerPost(route, request.deepCopy().put("sourceRunId", shortRun));
            assertEquals(200, callback.statusCode(), callback.body());
            String runId = WorkspaceJson.tryParse(callback.body()).path("runId").asText();
            var record = WorkspaceJson.tryParse(get("/ws/api/v1/runs/" + runId, aliceCookie).body());
            assertEquals(state.equals("success") ? "SUCCEEDED" : "FAILED", record.path("status").asText());
            assertEquals(3_000, record.path("durationMs").asLong());
        }
        assertEquals(3, repairRunSnapshot(release.id()).size());
        assertTrue(calls.stream().allMatch(call -> call.startsWith("GET " + runsPath + "scheduled__")));
        assertTrue(upstream.mutations.isEmpty());
        assertTrue(tableChecks.isEmpty(), tableChecks::toString);
    }

    @Test
    void qualityCallbacksRequireTheDispatchedPrincipalAndNeverReadTheEditorsCurrentTableGrants() throws Exception
    {
        var upstream = new GitReleaseUpstream();
        var release = publishQualityJob(upstream);
        String history = release.path() + "/quality";
        tableChecks.clear();
        denyTableAccess = true;
        assertEquals(400, post(release.path() + "/run", aliceCookie, Map.of("triggerType", "SCHEDULED")).statusCode());
        var manual = post(release.path() + "/run", aliceCookie, Map.of());
        assertEquals(200, manual.statusCode(), manual.body());
        String runId = WorkspaceJson.tryParse(manual.body()).path("id").asText();
        String key = "quality_valid_counts";
        String source = "uqp_" + runId;
        String node = EtlRelease.gitDagId("sales", release.id()) + ":" + source + ":node_" + key;
        var request = WorkspaceJson.MAPPER.createObjectNode()
                .put("tenant", "sales").put("servicePrincipalClientId", "sa-sales-etl")
                .put("jobId", release.id()).put("approvalId", release.approvalId())
                .put("payloadSha256", release.digest()).put("taskKey", key)
                .put("sourceRunId", source).put("runnerRunId", "uqp_" + ApprovalStore.sha256Hex(node));
        String route = "quality/resolve";
        assertEquals(403, post("/ws/api/v1/internal/etl/" + route, aliceCookie, request).statusCode());
        assertEquals(403, runnerPost(route, request.deepCopy().put("tenant", "finance")).statusCode());
        assertEquals(403, runnerPost(route, request.deepCopy().put("runnerRunId", "wrong")).statusCode());
        assertEquals(400, runnerPost(route, request.deepCopy().put("sql", "SELECT 1")).statusCode());
        var resolved = runnerPost(route, request);
        assertEquals(200, resolved.statusCode(), resolved.body());
        var rule = WorkspaceJson.tryParse(resolved.body());
        assertEquals("valid_counts", rule.path("ruleKey").asText());
        assertEquals("FAIL", rule.path("policy").asText());
        assertTrue(rule.path("countSql").asText().contains("failed_rows"));
        assertFalse(rule.path("countSql").asText().contains("HAVING"));
        assertEquals(runId, rule.path("runId").asText());
        request.remove("sourceRunId");
        request.remove("runnerRunId");
        request.put("runId", runId).put("attempt", 1)
                .put("ruleKey", "valid_counts").put("ruleSha256", rule.path("ruleSha256").asText())
                .put("policy", "FAIL").put("outcome", "PASSED").put("inputCount", "9007199254741001").put("invalidCount", "0");
        var write = runnerPost("quality/observations", request);
        assertEquals(201, write.statusCode(), write.body());
        assertTrue(WorkspaceJson.tryParse(write.body()).path("created").asBoolean());
        assertEquals(200, runnerPost("quality/observations", request).statusCode());
        assertEquals(409, runnerPost("quality/observations", request.deepCopy().put("inputCount", "2")).statusCode());
        var response = get(history, aliceCookie);
        assertEquals(200, response.statusCode(), response.body());
        var trend = WorkspaceJson.tryParse(response.body());
        assertTrue(trend.path("canViewCounts").asBoolean());
        assertEquals(1, trend.at("/runs/0/observations").size());
        assertEquals("9007199254741001", trend.at("/runs/0/observations/0/inputCount").asText());
        assertFalse(response.body().contains("SELECT"));
        assertFalse(response.body().contains("sa-sales-etl"));
        assertEquals(400, get(history + "?limit=101", aliceCookie).statusCode());
        assertEquals(404, get(history, otherTenantCookie).statusCode());
        assertEquals(200, put("/ws/api/v1/acl/job/" + release.id(), aliceCookie, Map.of("entries",
                List.of(Map.of("granteeId", "runner", "permission", "VIEWER")))).statusCode());
        var limited = get(history, loginCookie("runner"));
        assertEquals(200, limited.statusCode(), limited.body());
        var reduced = WorkspaceJson.tryParse(limited.body());
        assertFalse(reduced.path("canViewCounts").asBoolean());
        assertFalse(reduced.at("/runs/0/observations/0").required("blocked").asBoolean());
        for (String restricted : List.of("outcome", "policy", "inputCount", "invalidCount")) {
            assertTrue(reduced.findValues(restricted).isEmpty(), restricted);
        }
        assertTrue(tableChecks.isEmpty());
    }

    private HttpResponse<String> get(String path, String cookie)
            throws Exception
    {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path)).GET();
        if (cookie != null) b.header("Cookie", cookie);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> post(String path, String cookie, Object body)
            throws Exception
    {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(WorkspaceJson.write(body), StandardCharsets.UTF_8));
        if (cookie != null) b.header("Cookie", cookie);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> put(String path, String cookie, Object body)
            throws Exception
    {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(WorkspaceJson.write(body), StandardCharsets.UTF_8));
        if (cookie != null) b.header("Cookie", cookie);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> postRaw(String path, String body, String sig)
            throws Exception
    {
        HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .header("Content-Type", "application/json")
                .header("X-Uqp-Signature", sig)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String hmac(String secret, String body)
            throws Exception
    {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
    }

    private static void reply(HttpExchange ex, int status, String body)
            throws IOException
    {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }
}
