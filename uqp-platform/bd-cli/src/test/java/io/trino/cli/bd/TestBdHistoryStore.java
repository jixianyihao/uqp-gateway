package io.trino.cli.bd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestBdHistoryStore
{
    private static final long NOW = 1_800_000_000L;
    private static final long DAY = 86_400L;

    @TempDir
    Path temp;

    private Path db()
    {
        return temp.resolve("home").resolve("history.db");
    }

    private BdHistoryStore open()
            throws Exception
    {
        return BdHistoryStore.open(db());
    }

    private static BdHistoryStore.Entry entry(String cid, String sql, String status, long executedAt)
    {
        BdHistoryStore.Entry e = new BdHistoryStore.Entry();
        e.cid = cid;
        e.sql = sql;
        e.status = status;
        e.executedAt = executedAt;
        e.queryId = "q" + executedAt;
        return e;
    }

    private static List<BdHistoryStore.Entry> search(BdHistoryStore store, String words)
            throws Exception
    {
        return store.list(Optional.empty(), Optional.empty(), Optional.of(words), 100);
    }

    @Test
    void schemaHasTheLldTablesColumnsAndFts5()
            throws Exception
    {
        try (BdHistoryStore store = open()) {
            store.record(entry("48", "SELECT 1", BdHistoryStore.SUCCEEDED, NOW));
        }
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db()); Statement st = conn.createStatement()) {
            assertThat(columns(st, "query_history")).containsExactly("id", "executed_at", "query_id", "cid", "schema_name", "engine",
                    "tables_hint", "sql_text", "sql_hash", "sql_truncated", "status", "error_code", "error_msg", "elapsed_ms", "row_count",
                    "truncated", "caller", "session_id", "catalog_name");
            assertThat(columns(st, "saved_query")).containsExactly("name", "cid", "schema_name", "engine", "sql_text", "description",
                    "tags", "use_count", "last_used_at", "created_at", "updated_at", "catalog_name");
            try (ResultSet rs = st.executeQuery("SELECT sql FROM sqlite_master WHERE name = 'query_history_fts'")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).contains("fts5").contains("content='query_history'");
            }
            Set<String> indexes = new LinkedHashSet<>();
            try (ResultSet rs = st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'query_history'")) {
                while (rs.next()) {
                    indexes.add(rs.getString(1));
                }
            }
            assertThat(indexes).contains("idx_hist_time", "idx_hist_cid_time", "idx_hist_hash");
        }
    }

    private static List<String> columns(Statement st, String table)
            throws Exception
    {
        List<String> names = new ArrayList<>();
        try (ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                names.add(rs.getString("name"));
            }
        }
        return names;
    }

    @Test
    void searchTreatsDotsDashesQuotesAndKeywordsAsText()
            throws Exception
    {
        try (BdHistoryStore store = open()) {
            store.record(entry("48", "SELECT * FROM sales.orders", BdHistoryStore.SUCCEEDED, NOW));
            store.record(entry("48", "SELECT * FROM `order-items`", BdHistoryStore.SUCCEEDED, NOW + 1));
            store.record(entry("48", "SELECT * FROM t WHERE a IS NOT NULL", BdHistoryStore.SUCCEEDED, NOW + 2));
            assertThat(search(store, "sales.orders")).hasSize(1);
            assertThat(search(store, "order-items")).hasSize(1);
            assertThat(search(store, "NOT")).hasSize(1);
            assertThat(search(store, "select")).hasSize(3);
            assertThat(search(store, "\"unbalanced")).isEmpty();
            assertThat(search(store, ". -")).isEmpty();
        }
    }

    @Test
    void filtersByCidStatusAndTableHint()
            throws Exception
    {
        try (BdHistoryStore store = open()) {
            store.record(entry("48", "SELECT * FROM uqp_biz.daily_sales", BdHistoryStore.SUCCEEDED, NOW));
            store.record(entry("30", "SELECT * FROM events", BdHistoryStore.FAILED, NOW + 1));
            store.record(entry("30", "SELECT * FROM events", BdHistoryStore.CANCELED, NOW + 2));
            assertThat(store.list(Optional.of("c30"), Optional.empty(), Optional.empty(), 10)).hasSize(2);
            assertThat(store.list(Optional.of("48"), Optional.of("ok"), Optional.empty(), 10)).hasSize(1);
            assertThat(store.list(Optional.empty(), Optional.of("fail"), Optional.empty(), 10)).hasSize(2);
            // the table hint is indexed too: "daily_sales" finds "uqp_biz.daily_sales"
            assertThat(search(store, "daily_sales")).extracting(e -> e.tables).containsExactly("uqp_biz.daily_sales");
            assertThatThrownBy(() -> store.list(Optional.empty(), Optional.of("maybe"), Optional.empty(), 10))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void longSqlIsCappedFlaggedAndNeverRecommended()
            throws Exception
    {
        String longSql = "SELECT '" + "界".repeat(30_000) + "'";
        try (BdHistoryStore store = open()) {
            store.record(entry("48", longSql, BdHistoryStore.SUCCEEDED, NOW));
            store.record(entry("48", "SELECT 1", BdHistoryStore.SUCCEEDED, NOW));
            BdHistoryStore.Entry stored = store.list(Optional.empty(), Optional.empty(), Optional.empty(), 10).stream()
                    .filter(e -> e.sqlTruncated).findFirst().orElseThrow();
            assertThat(stored.sql.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(BdHistoryStore.MAX_SQL_BYTES);
            assertThat(longSql).startsWith(stored.sql);
            assertThat(store.topQueries(Optional.empty(), Optional.empty(), 30, 10, NOW)).extracting(q -> q.sql).containsExactly("SELECT 1");
        }
    }

    @Test
    void pruneDropsOldRowsAndKeepsTheSearchIndexInStep()
            throws Exception
    {
        try (BdHistoryStore store = open()) {
            store.record(entry("48", "SELECT * FROM ancient_table", BdHistoryStore.SUCCEEDED, NOW - BdHistoryStore.KEEP_SECONDS - 60));
            store.record(entry("48", "SELECT * FROM fresh_table", BdHistoryStore.SUCCEEDED, NOW));
            store.prune(NOW);
            assertThat(search(store, "ancient_table")).isEmpty();
            assertThat(search(store, "fresh_table")).hasSize(1);
        }
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db());
                Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery("SELECT count(*) FROM query_history_fts WHERE query_history_fts MATCH 'ancient_table'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).as("pruned rows must leave the search index too").isZero();
        }
    }

    @Test
    void pruneKeepsTheNewestRowsAndSavedQueries()
            throws Exception
    {
        try (BdHistoryStore store = open()) {
            for (int i = 0; i < 8; i++) {
                store.record(entry("48", "SELECT " + i + " AS n FROM row_table", BdHistoryStore.SUCCEEDED, NOW));
            }
            BdHistoryStore.SavedQuery saved = new BdHistoryStore.SavedQuery();
            saved.name = "old";
            saved.sql = "SELECT 1";
            store.save(saved, NOW - 1000 * DAY);
            store.prune(NOW, 5);
            assertThat(search(store, "row_table")).extracting(e -> e.sql)
                    .containsExactly("SELECT 7 AS n FROM row_table", "SELECT 6 AS n FROM row_table", "SELECT 5 AS n FROM row_table",
                            "SELECT 4 AS n FROM row_table", "SELECT 3 AS n FROM row_table");
            assertThat(store.saved("old")).isPresent();
        }
    }

    @Test
    void topRanksByFrequencyAndRecencyWithA14DayHalfLife()
            throws Exception
    {
        try (BdHistoryStore store = open()) {
            // three runs 28 days ago (0.25 each) lose to one run today (1.0)
            for (int i = 0; i < 3; i++) {
                store.record(entry("48", "SELECT * FROM uqp_biz.old_report", BdHistoryStore.SUCCEEDED, NOW - 28 * DAY));
            }
            store.record(entry("48", "SELECT * FROM uqp_biz.daily_sales", BdHistoryStore.SUCCEEDED, NOW));
            // failures and other datasources do not count
            store.record(entry("48", "SELECT * FROM broken", BdHistoryStore.FAILED, NOW));
            store.record(entry("30", "SELECT * FROM events", BdHistoryStore.SUCCEEDED, NOW));
            List<BdHistoryStore.TopQuery> top = store.topQueries(Optional.of("c48"), Optional.empty(), 30, 10, NOW);
            assertThat(top).extracting(q -> q.sql).containsExactly("SELECT * FROM uqp_biz.daily_sales", "SELECT * FROM uqp_biz.old_report");
            assertThat(top.get(1).runs).isEqualTo(3);
            assertThat(top.get(1).score).isCloseTo(0.75, org.assertj.core.data.Offset.offset(0.001));
            assertThat(store.topQueries(Optional.empty(), Optional.of("old_report"), 30, 10, NOW)).extracting(q -> q.sql)
                    .containsExactly("SELECT * FROM uqp_biz.old_report");
            assertThat(store.topQueries(Optional.empty(), Optional.empty(), 7, 10, NOW)).extracting(q -> q.sql)
                    .doesNotContain("SELECT * FROM uqp_biz.old_report");
            assertThat(store.topTables(Optional.of("48"), 30, 10, NOW)).extracting(t -> t.table)
                    .containsExactly("uqp_biz.daily_sales", "uqp_biz.old_report");
        }
    }

    @Test
    void savedQueryReplacementKeepsUseCountAndCreationTime()
            throws Exception
    {
        try (BdHistoryStore store = open()) {
            BdHistoryStore.SavedQuery query = new BdHistoryStore.SavedQuery();
            query.name = "daily";
            query.cid = "48";
            query.schema = "uqp_biz";
            query.catalog = "hive";
            query.sql = "SELECT * FROM daily_sales WHERE dt = '${dt}'";
            store.save(query, NOW);
            store.markUsed("daily", NOW + 1);
            store.markUsed("daily", NOW + 2);
            query.sql = "SELECT 1";
            query.catalog = "";
            store.save(query, NOW + 3);
            BdHistoryStore.SavedQuery saved = store.saved("daily").orElseThrow();
            assertThat(saved.sql).isEqualTo("SELECT 1");
            assertThat(saved.catalog).isEmpty();
            assertThat(saved.useCount).isEqualTo(2);
            assertThat(saved.lastUsedAt).isEqualTo(NOW + 2);
            assertThat(saved.createdAt).isEqualTo(NOW);
            assertThat(saved.updatedAt).isEqualTo(NOW + 3);
        }
    }

    @Test
    void exportAndImportMoveSavedQueriesAndSuccessfulHistory()
            throws Exception
    {
        Path file = temp.resolve("export.json");
        try (BdHistoryStore store = open()) {
            BdHistoryStore.Entry entry = entry("48", "SELECT 1", BdHistoryStore.SUCCEEDED, NOW);
            for (String catalog : new String[] {null, "", "hive", "iceberg"}) {
                entry.catalog = catalog;
                store.record(entry);
            }
            store.record(entry("48", "SELECT broken", BdHistoryStore.FAILED, NOW + 1));
            BdHistoryStore.SavedQuery query = new BdHistoryStore.SavedQuery();
            query.name = "daily";
            query.cid = "48";
            query.catalog = "hive";
            query.sql = "SELECT 2";
            store.save(query, NOW);
            store.exportTo(file, NOW);
        }
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(file))).isEqualTo("rw-------");
        }
        try (BdHistoryStore other = BdHistoryStore.open(temp.resolve("other").resolve("history.db"))) {
            assertThat(other.importFrom(file)).containsExactly(1, 4);
            // importing again changes nothing
            assertThat(other.importFrom(file)).containsExactly(0, 0);
            BdHistoryStore.SavedQuery saved = other.saved("daily").orElseThrow();
            assertThat(saved.sql).isEqualTo("SELECT 2");
            assertThat(saved.catalog).isEqualTo("hive");
            List<BdHistoryStore.Entry> entries = other.list(Optional.empty(), Optional.empty(), Optional.empty(), 10);
            assertThat(entries).extracting(e -> e.sql).containsOnly("SELECT 1");
            assertThat(entries).extracting(e -> e.catalog).containsExactlyInAnyOrder(null, "", "hive", "iceberg");
            assertThat(other.topQueries(Optional.empty(), Optional.empty(), 30, 10, NOW))
                    .extracting(q -> q.catalog).containsExactlyInAnyOrder(null, "", "hive", "iceberg");
        }
        Path notAnExport = Files.writeString(temp.resolve("other.json"), "{\"hello\":1}");
        try (BdHistoryStore other = BdHistoryStore.open(temp.resolve("other").resolve("history.db"))) {
            assertThatThrownBy(() -> other.importFrom(notAnExport)).hasMessageContaining("不是 bd-cli history export 导出的文件");
        }
    }

    @Test
    void importAcceptsV1RowsWithoutCatalog()
            throws Exception
    {
        Path file = Files.writeString(temp.resolve("legacy.json"), "{\"format\":\"bd-cli-history\",\"version\":1,"
                + "\"history\":[{\"sql\":\"SELECT 1\",\"status\":\"SUCCEEDED\",\"executedAt\":" + NOW + "}],"
                + "\"savedQueries\":[{\"name\":\"old\",\"sql\":\"SELECT 1\"}]}");
        try (BdHistoryStore store = open()) {
            assertThat(store.importFrom(file)).containsExactly(1, 1);
            assertThat(store.latest().orElseThrow().catalog).isNull();
            assertThat(store.saved("old").orElseThrow().catalog).isNull();
        }
    }

    @Test
    void previousSchemaAddsCatalogAndPreservesRows()
            throws Exception
    {
        try (BdHistoryStore store = open()) {
            store.record(entry("48", "SELECT * FROM daily_sales", BdHistoryStore.SUCCEEDED, NOW));
            BdHistoryStore.SavedQuery query = new BdHistoryStore.SavedQuery();
            query.name = "sales";
            query.sql = "SELECT * FROM daily_sales";
            store.save(query, NOW);
        }
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db()); Statement st = conn.createStatement()) {
            st.execute("ALTER TABLE query_history DROP COLUMN catalog_name");
            st.execute("ALTER TABLE saved_query DROP COLUMN catalog_name");
        }
        try (BdHistoryStore store = open()) {
            assertThat(search(store, "daily_sales")).singleElement().satisfies(e -> assertThat(e.catalog).isNull());
            assertThat(store.saved("sales").orElseThrow().catalog).isNull();
            BdHistoryStore.Entry entry = entry("48", "SELECT 2", BdHistoryStore.SUCCEEDED, NOW + 1);
            entry.catalog = "iceberg";
            store.record(entry);
        }
        try (BdHistoryStore store = open()) {
            assertThat(store.latest().orElseThrow().catalog).isEqualTo("iceberg");
        }
    }

    @Test
    void earlierBdCliTablesAreMigrated()
            throws Exception
    {
        Files.createDirectories(db().getParent());
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db()); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE history (id INTEGER PRIMARY KEY AUTOINCREMENT, query_id TEXT, cid TEXT NOT NULL, sql_text TEXT NOT NULL,"
                    + " status TEXT NOT NULL, row_count INTEGER NOT NULL DEFAULT 0, elapsed_ms INTEGER NOT NULL DEFAULT 0, executed_at INTEGER NOT NULL)");
            st.execute("CREATE VIRTUAL TABLE history_fts USING fts5(sql_text, cid, content='history', content_rowid='id')");
            st.execute("CREATE TABLE bookmarks (name TEXT PRIMARY KEY, cid TEXT NOT NULL, sql_text TEXT NOT NULL, description TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL)");
            st.execute("INSERT INTO history (query_id, cid, sql_text, status, row_count, elapsed_ms, executed_at) VALUES ('q0', '48', 'SELECT * FROM daily_sales', 'FINISHED', 3, 7, " + NOW + ")");
            st.execute("INSERT INTO history (query_id, cid, sql_text, status, executed_at) VALUES ('q1', '48', 'SELEC', 'FAILED', " + NOW + ")");
            st.execute("INSERT INTO bookmarks VALUES ('top_sales', '48', 'SELECT region FROM daily_sales', 'Region', " + NOW + ")");
        }
        try (BdHistoryStore store = open()) {
            assertThat(store.list(Optional.empty(), Optional.empty(), Optional.empty(), 10)).extracting(e -> e.status)
                    .containsExactlyInAnyOrder(BdHistoryStore.SUCCEEDED, BdHistoryStore.FAILED);
            assertThat(search(store, "daily_sales")).singleElement().satisfies(e -> assertThat(e.catalog).isNull());
            assertThat(store.saved("top_sales").orElseThrow().catalog).isNull();
            assertThat(store.saved("top_sales").orElseThrow().description).isEqualTo("Region");
        }
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + db()); Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery("SELECT count(*) FROM sqlite_master WHERE name IN ('history', 'history_fts', 'bookmarks')")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }
    }

    @Test
    void databaseAndDirectoryArePrivate()
            throws Exception
    {
        if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            return;
        }
        Path home = db().getParent();
        Files.createDirectories(home);
        Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwxr-xr-x"));
        try (BdHistoryStore store = open()) {
            store.record(entry("48", "SELECT 1", BdHistoryStore.SUCCEEDED, NOW));
        }
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(db()))).isEqualTo("rw-------");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(home))).isEqualTo("rwx------");
    }

    @Test
    void concurrentWritersKeepEveryRow()
            throws Exception
    {
        try (BdHistoryStore store = open()) {
            store.record(entry("48", "SELECT 0", BdHistoryStore.SUCCEEDED, NOW));
        }
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Void>> writers = new ArrayList<>();
            for (int w = 0; w < 4; w++) {
                int writer = w;
                writers.add(pool.submit(() -> {
                    try (BdHistoryStore store = open()) {
                        for (int i = 0; i < 25; i++) {
                            store.record(entry("48", "SELECT " + writer + i + " FROM concurrent_table", BdHistoryStore.SUCCEEDED, NOW));
                        }
                    }
                    return null;
                }));
            }
            for (Future<Void> writer : writers) {
                writer.get();
            }
        }
        finally {
            pool.shutdownNow();
        }
        try (BdHistoryStore store = open()) {
            assertThat(store.list(Optional.empty(), Optional.empty(), Optional.of("concurrent_table"), 1000)).hasSize(100);
        }
    }

    @Test
    void unusableLocationFailsFast()
            throws Exception
    {
        Path blocker = Files.writeString(temp.resolve("file"), "x");
        assertThatThrownBy(() -> BdHistoryStore.open(blocker.resolve("history.db"))).isInstanceOf(java.io.IOException.class);
    }
}
