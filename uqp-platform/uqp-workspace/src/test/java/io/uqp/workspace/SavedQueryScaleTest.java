package io.uqp.workspace;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.uqp.workspace.store.WorkspaceStore;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_PG_URL", matches = "jdbc:postgresql:.+")
@EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_SCALE_TEST", matches = "1")
class SavedQueryScaleTest
{
    private static final int USERS = 3_000;
    private static final int GRANTEES = 30;

    @Test
    void mixedSavedQueryLists() throws Exception
    {
        String schema = "ws_scale_" + UUID.randomUUID().toString().replace("-", "");
        PGSimpleDataSource data = new PGSimpleDataSource();
        data.setUrl(System.getenv("UQP_WORKSPACE_TEST_PG_URL"));
        data.setUser(System.getenv().getOrDefault("UQP_TEST_PG_USER", "postgres"));
        data.setPassword(System.getenv().getOrDefault("UQP_TEST_PG_PASSWORD", ""));
        Jdbi admin = Jdbi.create(data);
        admin.useHandle(h -> h.execute("CREATE SCHEMA " + schema));
        try {
            data.setCurrentSchema(schema);
            Flyway.configure().dataSource(data).schemas(schema).load().migrate();
            HikariConfig config = new HikariConfig();
            config.setDataSource(data);
            config.setMaximumPoolSize(12);
            try (var pool = new HikariDataSource(config)) {
                Jdbi db = Jdbi.create(pool);
                seed(db);
                WorkspaceStore store = new WorkspaceStore(db);
                measure(store, 30);
                measure(store, 100);
            }
        }
        finally {
            admin.useHandle(h -> h.execute("DROP SCHEMA " + schema + " CASCADE"));
        }
    }

    private static void seed(Jdbi db)
    {
        db.useHandle(h -> {
            h.execute("""
                    INSERT INTO ws_query (id, tenant, name, sql_text, owner)
                    SELECT 'q-' || u || '-' || n, 'scale', 'Query ' || n, 'SELECT 3', 'user-' || u
                    FROM generate_series(0, ?) AS users(u) CROSS JOIN generate_series(0, 9) AS queries(n)
                    """, USERS - 1);
            h.execute("""
                    INSERT INTO ws_query_version (id, tenant, query_id, version_num, sql_text, author)
                    SELECT q.id || '-v' || v, q.tenant, q.id, v, 'SELECT ' || v, q.owner
                    FROM ws_query q CROSS JOIN generate_series(1, 3) AS versions(v)
                    """);
            h.execute("""
                    INSERT INTO ws_acl (id, tenant, resource_kind, resource_id, grantee_kind, grantee_id, permission, granted_by)
                    SELECT 'grant-' || u, 'scale', 'query', 'q-' || (u + 1) || '-0', 'USER', 'user-' || u, 'VIEW', 'user-' || (u + 1)
                    FROM generate_series(0, ?) AS users(u)
                    """, GRANTEES - 1);
            h.execute("ANALYZE ws_query, ws_query_version, ws_acl");
        });
    }

    private static void measure(WorkspaceStore store, int workers) throws Exception
    {
        long[] nanos = new long[USERS];
        var tasks = IntStream.range(0, USERS).<Callable<Void>>mapToObj(user -> () -> {
            String account = "user-" + user;
            boolean summary = user % 2 == 0;
            long start = System.nanoTime();
            var rows = summary ? store.listQuerySummaries("scale", account, false) : store.listQueries("scale", account, false);
            nanos[user] = System.nanoTime() - start;
            verify(user, rows, summary);
            return null;
        }).toList();
        try (var executor = Executors.newFixedThreadPool(workers)) {
            for (var warmup : executor.invokeAll(tasks.subList(0, 300))) {
                warmup.get();
            }
            long start = System.nanoTime();
            for (var result : executor.invokeAll(tasks)) {
                result.get();
            }
            double seconds = (System.nanoTime() - start) / 1e9;
            Arrays.sort(nanos);
            System.out.printf(Locale.ROOT,
                    "UQP_SCALE workers=%d samples=%d elapsed_ms=%.2f throughput_qps=%.2f p50_ms=%.2f p95_ms=%.2f p99_ms=%.2f%n",
                    workers, USERS, seconds * 1000, USERS / seconds,
                    nanos[USERS / 2 - 1] / 1e6, nanos[USERS * 95 / 100 - 1] / 1e6, nanos[USERS * 99 / 100 - 1] / 1e6);
        }
    }

    private static void verify(int user, List<Map<String, Object>> rows, boolean summary)
    {
        var expected = new HashMap<String, String>();
        for (int n = 0; n < 10; n++) {
            expected.put("q-" + user + "-" + n, "user-" + user);
        }
        if (user < GRANTEES) {
            expected.put("q-" + (user + 1) + "-0", "user-" + (user + 1));
        }
        assertEquals(expected.size(), rows.size(), "user-" + user);
        for (var row : rows) {
            String id = (String) row.get("id");
            assertEquals(expected.remove(id), row.get("owner"), id);
            if (summary) {
                assertFalse(row.containsKey("versions"));
                continue;
            }
            var versions = (List<?>) row.get("versions");
            assertEquals(3, versions.size(), id);
            for (int v = 1; v <= 3; v++) {
                var version = (Map<?, ?>) versions.get(v - 1);
                assertEquals(id + "-v" + v, version.get("id"));
                assertEquals(v, version.get("version"));
                assertEquals("SELECT " + v, version.get("sql"));
            }
        }
        assertEquals(Map.of(), expected);
    }
}
