package io.uqp.workspace.domain.engineering;

import com.sun.net.httpserver.HttpServer;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import io.uqp.authorization.TableAuthorizer.Access;
import io.uqp.workspace.ConsoleInternalClient.IdentitySnapshot;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceApp;
import io.uqp.workspace.WorkspaceConfig.SparkConnectConfig;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.apache.spark.connect.proto.ExecutePlanRequest;
import org.apache.spark.connect.proto.ExecutePlanResponse;
import org.apache.spark.connect.proto.SparkConnectServiceGrpc.SparkConnectServiceImplBase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SparkEtlAuthzTest
{
    private static final Access SALES = new Access("spark", "default", "spark_sales", false);
    private static final Access TARGET = new Access("spark", "dwd", "orders_daily", true);

    private static List<Access> analyze(String sql)
    {
        return SparkTableAccess.analyze(sql, "default", SparkConnectConfig.DISABLED.catalogPermissions(), false);
    }

    @Test
    void distinguishesWriteTargetFromAllReadSources()
    {
        List<Access> expected = List.of(TARGET, SALES, new Access("spark", "dim", "region", false));
        String query = "SELECT * FROM default.spark_sales JOIN dim.region r ON 1=1";
        assertEquals(expected, analyze("INSERT INTO dwd.orders_daily " + query));
        assertEquals(expected, analyze("INSERT OVERWRITE TABLE `dwd`.`orders_daily` " + query));
        assertEquals(List.of(TARGET), analyze("INSERT OVERWRITE TABLE dwd.orders_daily (id, label) VALUES (1, 'a'), (2, 'b')"));
        assertEquals(expected, analyze("CREATE TABLE dwd.orders_daily USING iceberg AS " + query));
        assertEquals(List.of(TARGET, new Access("spark", "dwd", "orders_daily", false)),
                analyze("INSERT INTO dwd.orders_daily SELECT * FROM dwd.orders_daily"));
        assertEquals(List.of(SALES), analyze("DESCRIBE default.spark_sales"));
        assertEquals(List.of(), analyze("SELECT 'FROM ignored', 1; -- FROM ignored"));
        assertEquals(List.of(SALES), analyze("SELECT 'O''Brien', 'a'' FROM secret_audit ''b' FROM default.spark_sales"));
    }

    @Test
    void walksNestedRelationsAndScopesAliasesOnlyAfterTheirDefinition()
    {
        assertEquals(List.of(SALES, new Access("spark", "dim", "region", false),
                        new Access("spark", "default", "secret_audit", false)),
                analyze("""
                        WITH spark_sales AS (SELECT * FROM spark_sales),
                             c AS (SELECT * FROM spark_sales)
                        SELECT * FROM c, /* comment */ dim.region r
                        WHERE r.id IN (SELECT id FROM secret_audit)
                        """));
        assertEquals(List.of(SALES, new Access("spark", "default", "other", false)),
                analyze("WITH other AS (SELECT * FROM spark_sales) SELECT * FROM other, default.other"));
    }

    @Test
    void permissionKeysComeFromConfiguredCatalogAndValidatedDatabase()
    {
        var mapping = Map.of("spark_catalog", "warehouse", "lake", "verifiedSource");
        assertEquals(List.of(new Access("verifiedSource", "sales", "orders", false),
                        new Access("warehouse", "metrics", "users", false)),
                SparkTableAccess.analyze("SELECT * FROM LaKe.sales.orders, users", "Metrics", mapping, true));
        assertEquals("CATALOG_DENIED", assertThrows(WorkspaceApiException.class,
                () -> analyze("SELECT * FROM unknown.sales.orders")).code());
        assertThrows(WorkspaceApiException.class, () -> SparkTableAccess.analyze("SELECT * FROM lake.orders", "default", mapping, true));
        assertThrows(WorkspaceApiException.class, () -> SparkTableAccess.analyze("SELECT * FROM sales", "other.db", mapping, true));
    }

    @Test
    void rejectsUnknownOrAmbiguousSqlAndReadOnlyWrites()
    {
        for (String sql : List.of(
                "SELECT 1; SELECT * FROM spark_sales",
                "SELECT * FROM parquet.`/warehouse/data`",
                "SELECT * FROM IDENTIFIER('spark_sales')",
                "SELECT * FROM TABLE(my_func())",
                "SELECT reflect /* comment */ ('example','method')",
                "SELECT `JAVA_METHOD` ('example','method')",
                "SELECT * FROM ${table}",
                "LOAD DATA INPATH 's3://data' INTO TABLE spark_sales",
                "CREATE TABLE t WITH (location = 's3://data') AS SELECT 1",
                "USE other",
                "SHOW TABLES",
                "SELECT * FROM spark_sales WHERE id IN (SELECT id FROM)",
                "SELECT 1 /* unterminated")) {
            assertThrows(WorkspaceApiException.class, () -> analyze(sql), sql);
        }
        for (String sql : List.of(" /* comment */ INSERT INTO dwd.orders_daily SELECT 1",
                "INSERT OVERWRITE TABLE dwd.orders_daily SELECT 1", "DROP TABLE spark_sales",
                "DELETE FROM spark_sales WHERE 1=1", "CREATE TABLE t AS SELECT 1",
                "ALTER TABLE dwd.orders_daily ADD COLUMN channel STRING",
                "ALTER TABLE dwd.orders_daily ADD PARTITION FIELD days(dt)",
                "CALL spark_catalog.system.rollback_to_snapshot(table => 'dwd.orders_daily', snapshot_id => 123)")) {
            assertEquals("READ_ONLY_MODE", assertThrows(WorkspaceApiException.class,
                    () -> SparkTableAccess.analyze(sql, "default", SparkConnectConfig.DISABLED.catalogPermissions(), true), sql).code());
        }
    }

    @Test
    void supportsControlledSparkIcebergDdlAndMaintenance()
    {
        assertEquals(List.of(TARGET), analyze("ALTER TABLE dwd.orders_daily ADD COLUMN channel VARCHAR"));
        assertEquals(List.of(TARGET), analyze("ALTER TABLE dwd.orders_daily DROP COLUMN note"));
        assertEquals(List.of(TARGET), analyze("ALTER TABLE dwd.orders_daily RENAME COLUMN amt TO amount"));
        assertEquals(List.of(TARGET, new Access("spark", "dwd", "orders_v2", true)),
                analyze("ALTER TABLE dwd.orders_daily RENAME TO dwd.orders_v2"));
        assertEquals(List.of(TARGET), analyze("ALTER TABLE dwd.orders_daily ADD PARTITION FIELD days(created_at)"));
        assertEquals(List.of(TARGET), analyze("ALTER TABLE dwd.orders_daily SET TBLPROPERTIES ('format-version'='2')"));
        assertEquals(List.of(TARGET), analyze("CREATE TABLE dwd.orders_daily (id BIGINT, dt DATE) USING ICEBERG PARTITIONED BY (days(dt))"));
        assertEquals(List.of(TARGET), analyze("CALL spark_catalog.system.rewrite_data_files(table => 'dwd.orders_daily')"));
        assertEquals(List.of(TARGET), analyze("CALL spark_catalog.system.rollback_to_snapshot(table => 'dwd.orders_daily', snapshot_id => 99)"));

        // Path-injection & unapproved system procedures remain strictly rejected
        assertThrows(WorkspaceApiException.class, () -> analyze("ALTER TABLE dwd.orders_daily SET TBLPROPERTIES ('write.data.path'='s3://evil')"));
        assertThrows(WorkspaceApiException.class, () -> analyze("CREATE TABLE dwd.orders_daily (id BIGINT) USING ICEBERG LOCATION 's3://evil'"));
        assertThrows(WorkspaceApiException.class, () -> analyze("CREATE TABLE dwd.orders_daily (id BIGINT) USING ICEBERG OPTIONS ('path' 's3://evil')"));
        assertThrows(WorkspaceApiException.class, () -> analyze("CALL spark_catalog.system.register_table('dwd.evil', 's3://evil')"));
        // Named table => argument cannot be spoofed by an earlier string argument, and trailing AS SELECT is analyzed
        assertEquals(List.of(TARGET), analyze("CALL spark_catalog.system.rewrite_data_files(where => 'sandbox.fake', table => 'dwd.orders_daily')"));
        assertEquals(List.of(TARGET, SALES),
                analyze("CREATE TABLE dwd.orders_daily (id BIGINT) USING ICEBERG AS SELECT * FROM default.spark_sales"));
        assertEquals(List.of(SALES),
                analyze("WITH MyCte AS (SELECT * FROM default.spark_sales) SELECT * FROM mycte"));
    }

    @Test
    void missingAuthzConfigurationCannotAuthorizeTableQueries()
    {
        try (SparkEtlClient client = new SparkEtlClient(SparkConnectConfig.DISABLED, "", null, HttpClient.newHttpClient())) {
            assertDoesNotThrow(() -> client.authorizeTables("alice", analyze("SELECT 1")));
            var unavailable = assertThrows(WorkspaceApiException.class, () -> client.authorizeTables("alice", List.of(SALES)));
            assertEquals(503, unavailable.status());
            assertEquals("AUTHZ_UNAVAILABLE", unavailable.code());
        }
    }

    @Test
    void rejectsMissingOrWrongOperationGrants()
            throws Exception
    {
        HttpServer authz = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        authz.createContext("/authz/accounts/alice/data-roles", ex -> {
            byte[] b = "{\"roles\":[\"r_analyst\"]}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        authz.createContext("/authz/table-grants", ex -> {
            String req = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String resp = req.contains("secret_audit")
                    ? "{\"grants\":[{\"permissionName\":\"spark\",\"schema\":\"default\",\"table\":\"secret_audit\",\"read\":[\"r_admin\"],\"write\":[\"r_admin\"]}]}"
                    : "{\"grants\":[{\"permissionName\":\"spark\",\"schema\":\"default\",\"table\":\"spark_sales\",\"read\":[\"r_analyst\",\"r_admin\"],\"write\":[\"r_admin\"]}]}";
            byte[] b = resp.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        authz.start();
        try (SparkEtlClient client = new SparkEtlClient(
                SparkConnectConfig.DISABLED,
                "http://127.0.0.1:" + authz.getAddress().getPort() + "/authz",
                null,
                HttpClient.newHttpClient())) {
            assertDoesNotThrow(() -> client.authorizeTables("alice", List.of(SALES)));

            WorkspaceApiException deniedRead = assertThrows(WorkspaceApiException.class,
                    () -> client.authorizeTables("alice", analyze("SELECT * FROM secret_audit")));
            assertEquals(403, deniedRead.status());
            assertEquals("TABLE_DENIED", deniedRead.body().get("code"));

            WorkspaceApiException deniedWrite = assertThrows(WorkspaceApiException.class,
                    () -> client.authorizeTables("alice", analyze("INSERT INTO spark_sales SELECT 1")));
            assertEquals(403, deniedWrite.status());
            assertEquals("TABLE_DENIED", deniedWrite.body().get("code"));

            // A response granting sales alone cannot authorize an omitted write target or extra source.
            assertEquals(403, assertThrows(WorkspaceApiException.class,
                    () -> client.authorizeTables("alice", List.of(TARGET, SALES))).status());
            assertEquals(403, assertThrows(WorkspaceApiException.class,
                    () -> client.authorizeTables("alice", analyze("SELECT * FROM spark_sales, missing_table"))).status());

            verifySparkDispatch("http://127.0.0.1:" + authz.getAddress().getPort() + "/authz");
        }
        finally {
            authz.stop(0);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_REDIS_URI", matches = "redis.+")
    void shortQueryCannotExpireAnotherSparkSlotEarly()
            throws IOException
    {
        String tenant = "spark-test-" + UUID.randomUUID();
        String key = "ws:spark:slots:z:" + tenant;
        var user = new AuthenticatedUser(null, new IdentitySnapshot("alice", List.of(), tenant, tenant, "",
                1, 2, "", false, "", false, List.of(), List.of(), null, 60, ""));
        String name = InProcessServerBuilder.generateName();
        var server = startSparkServer(name, new CopyOnWriteArrayList<>());
        try (var redis = WorkspaceApp.openRedis(System.getenv("UQP_WORKSPACE_TEST_REDIS_URI"), new GenericObjectPoolConfig<>(), 2000);
                var client = new SparkEtlClient(InProcessChannelBuilder.forName(name).directExecutor().build(),
                        SparkConnectConfig.DISABLED, "", redis, HttpClient.newHttpClient())) {
            try {
                long now = Instant.now().getEpochSecond();
                redis.zadd(key, now + 70, "other");
                redis.expire(key, 130);
                client.executeSql(user, "SELECT 1", "default", true, 10, 3600);
                assertTrue(redis.ttl(key) > 3600, "A longer query must extend the shared key lifetime");

                redis.zadd(key, now + 3660, "other");
                client.executeSql(user, "SELECT 1", "default", true, 10, 10);
                assertEquals(1L, redis.zcard(key));
                assertEquals((double) (now + 3660), redis.zscore(key, "other"));
                assertTrue(redis.ttl(key) > 3600, "A short query must preserve the active long query's slot");
            }
            finally {
                redis.del(key);
            }
        }
        finally {
            server.shutdownNow();
        }
    }

    private static Server startSparkServer(String name, List<ExecutePlanRequest> plans)
            throws IOException
    {
        return InProcessServerBuilder.forName(name).directExecutor().addService(new SparkConnectServiceImplBase()
        {
            @Override
            public void executePlan(ExecutePlanRequest request, StreamObserver<ExecutePlanResponse> observer)
            {
                plans.add(request);
                observer.onCompleted();
            }
        }).build().start();
    }

    private static void verifySparkDispatch(String authzUrl)
            throws Exception
    {
        var admin = new AuthenticatedUser(null, new IdentitySnapshot("alice", List.of(), "t1", "t1", "",
                1, 1, "", false, "", true, List.of("t1"), List.of(), null, 60, ""));
        var plans = new CopyOnWriteArrayList<ExecutePlanRequest>();
        String name = InProcessServerBuilder.generateName();
        var server = startSparkServer(name, plans);
        try (var client = new SparkEtlClient(InProcessChannelBuilder.forName(name).directExecutor().build(),
                SparkConnectConfig.DISABLED, authzUrl, null, HttpClient.newHttpClient())) {
            assertEquals("TABLE_DENIED", assertThrows(WorkspaceApiException.class, () -> client.executeSql(admin,
                    "SELECT * FROM secret_audit", "default", false, 10, 10)).code());
            assertEquals(0, plans.size());
            String sql = "SELECT * FROM spark_sales";
            var result = client.executeSql(admin, sql, "DEFAULT", true, 10, 10);
            assertEquals(List.of("spark.default.spark_sales"), result.get("authorizedTables"));
            assertEquals(3, plans.size());
            assertEquals("spark_catalog", plans.get(0).getPlan().getRoot().getCatalog().getSetCurrentCatalog().getCatalogName());
            assertEquals("default", plans.get(1).getPlan().getRoot().getCatalog().getSetCurrentDatabase().getDbName());
            assertEquals(sql, plans.get(2).getPlan().getRoot().getSql().getQuery());
            for (ExecutePlanRequest request : plans) {
                assertEquals("alice", request.getUserContext().getUserId());
                assertEquals(plans.getFirst().getSessionId(), request.getSessionId());
            }
        }
        finally {
            server.shutdownNow();
        }
    }
}
