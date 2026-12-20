package io.uqp.workspace.domain.catalog;

import com.sun.net.httpserver.HttpServer;
import io.javalin.Javalin;
import io.uqp.workspace.ConsoleInternalClient;
import io.uqp.workspace.WorkspaceApp;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import redis.clients.jedis.UnifiedJedis;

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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CatalogGovernanceTest
{
    @Test
    void sqlTableReferenceExtractorIgnoresCtesAndSplitsReadsFromWrites()
    {
        String sql = """
                -- Daily customer aggregation
                WITH active_cust AS (
                    SELECT c_custkey, c_nationkey FROM samples.tpch.customer WHERE c_acctbal > 0
                ),
                nation_map AS (
                    SELECT n_nationkey, n_name FROM "samples"."tpch"."nation"
                )
                INSERT INTO lake.dws.customer_summary
                SELECT a.c_custkey, n.n_name, o.o_totalprice
                FROM active_cust a
                JOIN nation_map n ON a.c_nationkey = n.n_nationkey
                LEFT JOIN tpch.orders o ON a.c_custkey = o.o_custkey
                WHERE o.o_comment <> 'FROM fake.table'
                """;
        var refs = SqlTableReferenceExtractor.extract(sql, "samples", "tpch");
        assertTrue(refs.writes().contains("lake.dws.customer_summary"));
        assertEquals(Set.of("samples.tpch.customer", "samples.tpch.nation", "samples.tpch.orders"), refs.reads());
        assertFalse(refs.reads().contains("active_cust"));
        assertFalse(refs.reads().contains("nation_map"));
        assertFalse(refs.reads().contains("fake.table"));
        assertTrue(SqlTableReferenceExtractor.matchesTable("samples.tpch.customer", "samples", "tpch", "customer"));
        assertTrue(SqlTableReferenceExtractor.matchesTable("tpch.customer", "samples", "tpch", "customer"));
        assertFalse(SqlTableReferenceExtractor.matchesTable("samples.tpch.orders", "samples", "tpch", "customer"));
    }

    @Test
    void parseCreateTableDdlExtractsTypeFormatLocationAndGroupedProperties()
    {
        String ddl = """
                CREATE TABLE lake.sales.orders (
                   order_id bigint,
                   amount decimal(18, 2)
                )
                WITH (
                   format = 'PARQUET',
                   location = 's3://corp-lake/sales/orders',
                   partitioning = ARRAY['dt'],
                   write.format.default = 'parquet'
                )
                """;
        var parsed = CatalogGovernanceService.parseCreateTableDdl(ddl);
        assertEquals("MANAGED", parsed.tableType());
        assertEquals("PARQUET", parsed.format());
        assertEquals("s3://corp-lake/sales/orders", parsed.location());
        var groups = CatalogGovernanceService.groupProperties(parsed.properties());
        assertTrue(groups.containsKey("storage"));
        assertTrue(groups.containsKey("iceberg"));
        assertEquals("parquet", groups.get("iceberg").get("write.format.default"));
    }

    @Test
    void tableDetailsPermissionsHistoryAndColumnProfileWorkEndToEndOverHttp(@TempDir Path tempDir)
            throws Exception
    {
        HttpServer mockUpstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            // Mock SSO introspect
            mockUpstream.createContext("/introspect", ex -> {
                byte[] out = WorkspaceJson.write(Map.of(
                        "active", true,
                        "sub", "alice",
                        "aud", "uqp-gateway",
                        "exp", Instant.now().plusSeconds(3600).getEpochSecond())).getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            // Mock Console internal identity
            mockUpstream.createContext("/internal/v1/workspace/identity/alice", ex -> {
                byte[] out = WorkspaceJson.write(Map.of(
                        "account", "alice",
                        "tenant", "t1",
                        "tenantName", "零售分析",
                        "deptPath", List.of("D0", "D1"),
                        "trinoQuota", 10,
                        "sparkQuota", 4,
                        "platformAdmin", false,
                        "adminTenants", List.of("t1"))).getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            // Mock AuthZ data roles & table grants
            mockUpstream.createContext("/accounts/alice/data-roles", ex -> {
                byte[] out = WorkspaceJson.write(Map.of("roles", List.of("sales_reader", "bi_analyst"))).getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            mockUpstream.createContext("/table-grants", ex -> {
                byte[] out = WorkspaceJson.write(Map.of("grants", List.of(Map.of(
                        "permissionName", "lake_perm",
                        "schema", "tpch",
                        "table", "customer",
                        "read", List.of("sales_reader", "exec_viewer"),
                        "write", List.of("etl_writer"))))).getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            // Mock Gateway catalogs, authorize, and statements
            mockUpstream.createContext("/uqp/v1/catalogs", ex -> {
                byte[] out = WorkspaceJson.write(List.of(Map.of(
                        "cid", "10",
                        "catalog", "lake",
                        "name", "湖仓主库",
                        "engine", "TRINO",
                        "permissionName", "lake_perm"))).getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            mockUpstream.createContext("/uqp/v1/authorize", ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (body.contains("INSERT INTO")) {
                    byte[] out = WorkspaceJson.write(Map.of("code", "TABLE_DENIED", "message", "缺少写权限")).getBytes(StandardCharsets.UTF_8);
                    ex.getResponseHeaders().add("Content-Type", "application/json");
                    ex.sendResponseHeaders(403, out.length);
                    ex.getResponseBody().write(out);
                    ex.close();
                    return;
                }
                byte[] out = WorkspaceJson.write(Map.of(
                        "allowed", true,
                        "account", "alice",
                        "tenant", "t1",
                        "fingerprint", "a".repeat(64))).getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            mockUpstream.createContext("/v1/statement", ex -> {
                String sql = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                Map<String, Object> page;
                if (sql.contains("SHOW CREATE TABLE")) {
                    page = Map.of(
                            "id", "q-ddl",
                            "columns", List.of(Map.of("name", "Create Table", "type", "varchar")),
                            "data", List.of(List.of("CREATE TABLE lake.tpch.customer (c_custkey bigint) WITH (format = 'PARQUET', location = 's3://lake/tpch/customer')")));
                }
                else if (sql.contains("$properties")) {
                    page = Map.of(
                            "id", "q-props",
                            "columns", List.of(Map.of("name", "key", "type", "varchar"), Map.of("name", "value", "type", "varchar")),
                            "data", List.of(List.of("format-version", "2"), List.of("write.format.default", "parquet")));
                }
                else if (sql.contains("$snapshots")) {
                    page = Map.of(
                            "id", "q-snap",
                            "columns", List.of(
                                    Map.of("name", "snapshot_id", "type", "bigint"),
                                    Map.of("name", "parent_id", "type", "bigint"),
                                    Map.of("name", "committed_at", "type", "timestamp"),
                                    Map.of("name", "operation", "type", "varchar"),
                                    Map.of("name", "summary", "type", "varchar")),
                            "data", List.of(List.of(88001122L, 88001100L, "2026-12-15T10:00:00Z", "append", "{\"added-records\":\"1500\"}")));
                }
                else if (sql.contains("APPROX_DISTINCT")) {
                    page = Map.of(
                            "id", "q-prof",
                            "columns", List.of(
                                    Map.of("name", "total_rows", "type", "bigint"),
                                    Map.of("name", "non_null_rows", "type", "bigint"),
                                    Map.of("name", "approx_distinct", "type", "bigint"),
                                    Map.of("name", "min_val", "type", "varchar"),
                                    Map.of("name", "max_val", "type", "varchar"),
                                    Map.of("name", "avg_len", "type", "double"),
                                    Map.of("name", "max_len", "type", "bigint")),
                            "data", List.of(List.of(1500L, 1485L, 1500L, "1", "1500", 3.5, 4L)));
                }
                else {
                    page = Map.of("id", "q-empty", "columns", List.of(), "data", List.of());
                }
                byte[] out = WorkspaceJson.write(page).getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
            });
            mockUpstream.start();

            String base = "http://127.0.0.1:" + mockUpstream.getAddress().getPort();
            Path tokenFile = tempDir.resolve("ws-token");
            Files.writeString(tokenFile, "internal-ws-token");
            HttpClient http = HttpClient.newHttpClient();
            ConsoleInternalClient consoleClient = new ConsoleInternalClient(base, tokenFile, http);
            Map<String, String> kv = new java.util.concurrent.ConcurrentHashMap<>();
            UnifiedJedis fakeRedis = new UnifiedJedis() {
                @Override
                public String setex(String key, long seconds, String value) {
                    kv.put(key, value);
                    return "OK";
                }

                @Override
                public String get(String key) {
                    return kv.get(key);
                }

                @Override
                public long del(String key) {
                    return kv.remove(key) != null ? 1L : 0L;
                }
            };
            WorkspaceAuth auth = new WorkspaceAuth("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8),
                    null, fakeRedis, consoleClient, base + "/introspect", "uqp-gateway", http, Clock.systemUTC());
            TrinoStatementBridge bridge = new TrinoStatementBridge(base, Set.of("127.0.0.1"), http, null, 200, 300, tempDir);
            CatalogGovernanceService service = new CatalogGovernanceService(null, null, null, auth, bridge, base, http);

            Javalin app = WorkspaceApp.createServer(
                    auth, null, bridge, consoleClient, null, null, null,
                    base, base,
                    List.of(new CatalogGovernanceRoutes(auth, service)::register),
                    null);
            app.start(0);
            try {
                String wsBase = "http://127.0.0.1:" + app.port();
                var logged = auth.loginWithSsoToken("sso-alice");
                String cookie = WorkspaceAuth.COOKIE_NAME + "=" + auth.encodeCookie(logged.cookie());

                // 1. table-details
                HttpResponse<String> detResp = http.send(HttpRequest.newBuilder(
                                URI.create(wsBase + "/ws/api/v1/catalogs/10/table-details?engine=TRINO&catalog=lake&schema=tpch&table=customer"))
                        .header("Cookie", cookie).GET().build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, detResp.statusCode(), detResp.body());
                var det = WorkspaceJson.tryParse(detResp.body());
                assertTrue(det.path("iceberg").asBoolean());
                assertEquals("s3://lake/tpch/customer", det.path("storageLocation").asText());
                assertEquals("lake_perm", det.path("permissionName").asText());

                // 2. table-permissions
                HttpResponse<String> permResp = http.send(HttpRequest.newBuilder(
                                URI.create(wsBase + "/ws/api/v1/catalogs/10/table-permissions?engine=TRINO&catalog=lake&schema=tpch&table=customer"))
                        .header("Cookie", cookie).GET().build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, permResp.statusCode(), permResp.body());
                var perm = WorkspaceJson.tryParse(permResp.body());
                assertTrue(perm.path("canRead").asBoolean());
                assertFalse(perm.path("canWrite").asBoolean());
                assertEquals(3, perm.path("grants").size());
                assertEquals("sales_reader", perm.path("grants").get(0).path("principal").asText());
                assertTrue(perm.path("grants").get(0).path("matched").asBoolean());

                // 3. table-history (Iceberg snapshots)
                HttpResponse<String> histResp = http.send(HttpRequest.newBuilder(
                                URI.create(wsBase + "/ws/api/v1/catalogs/10/table-history?engine=TRINO&catalog=lake&schema=tpch&table=customer"))
                        .header("Cookie", cookie).GET().build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, histResp.statusCode(), histResp.body());
                var hist = WorkspaceJson.tryParse(histResp.body());
                assertTrue(hist.path("snapshotsSupported").asBoolean());
                assertEquals(1, hist.path("snapshotCount").asInt());
                assertTrue(hist.path("events").get(0).path("timeTravelSql").asText().contains("FOR VERSION AS OF 88001122"));

                // 4. column-profile
                HttpResponse<String> profResp = http.send(HttpRequest.newBuilder(
                                URI.create(wsBase + "/ws/api/v1/catalogs/10/column-profile"))
                        .header("Cookie", cookie)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(WorkspaceJson.write(Map.of(
                                "engine", "TRINO", "catalog", "lake", "schema", "tpch", "table", "customer", "column", "c_custkey"))))
                        .build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, profResp.statusCode(), profResp.body());
                var prof = WorkspaceJson.tryParse(profResp.body());
                assertEquals(1500L, prof.path("totalRows").asLong());
                assertEquals(15L, prof.path("nullRows").asLong());
                assertEquals(99.0, prof.path("nonNullPct").asDouble());
            }
            finally {
                app.stop();
                bridge.shutdown();
            }
        }
        finally {
            mockUpstream.stop(0);
        }
    }
}
