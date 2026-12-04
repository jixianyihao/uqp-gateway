package io.trino.cli.bd;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.ToDoubleFunction;
import java.util.stream.Collectors;

/**
 * Personal query history and saved queries (LLD 10.2) in $BD_CLI_HOME/history.db (0600): FTS5 search over
 * SQL text and table hints, ranking by frequency x recency (half-life 14 days), retention of the newest
 * 10,000 rows within 90 days (saved queries never expire). Never stores tokens, passwords or results.
 */
public final class BdHistoryStore
        implements AutoCloseable
{
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";
    public static final String CANCELED = "CANCELED";

    static final int MAX_SQL_BYTES = 64 * 1024;
    static final int MAX_ERROR_CHARS = 2000;
    static final int KEEP_ROWS = 10_000;
    static final long KEEP_SECONDS = 90L * 24 * 3600;
    static final double HALF_LIFE_DAYS = 14.0;
    static final String EXPORT_FORMAT = "bd-cli-history";
    private static final int PRUNE_EVERY = 100;
    private static final int RANKING_WINDOW = 5000;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String[] SCHEMA = {
            "CREATE TABLE IF NOT EXISTS query_history ("
                    + " id INTEGER PRIMARY KEY AUTOINCREMENT,"
                    + " executed_at INTEGER NOT NULL,"
                    + " query_id TEXT,"
                    + " cid TEXT NOT NULL,"
                    + " schema_name TEXT,"
                    + " engine TEXT,"
                    + " tables_hint TEXT,"
                    + " sql_text TEXT NOT NULL,"
                    + " sql_hash TEXT NOT NULL,"
                    + " sql_truncated INTEGER NOT NULL DEFAULT 0,"
                    + " status TEXT NOT NULL,"
                    + " error_code TEXT,"
                    + " error_msg TEXT,"
                    + " elapsed_ms INTEGER,"
                    + " row_count INTEGER,"
                    + " truncated INTEGER NOT NULL DEFAULT 0,"
                    + " caller TEXT NOT NULL DEFAULT 'human',"
                    + " session_id TEXT,"
                    + " catalog_name TEXT)",
            "CREATE INDEX IF NOT EXISTS idx_hist_time ON query_history(executed_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_hist_cid_time ON query_history(cid, executed_at DESC)",
            "CREATE INDEX IF NOT EXISTS idx_hist_hash ON query_history(sql_hash, status)",
            "CREATE VIRTUAL TABLE IF NOT EXISTS query_history_fts USING fts5("
                    + "sql_text, tables_hint, content='query_history', content_rowid='id')",
            // keeps the external-content index in step with the table
            "CREATE TRIGGER IF NOT EXISTS query_history_ai AFTER INSERT ON query_history BEGIN"
                    + " INSERT INTO query_history_fts(rowid, sql_text, tables_hint) VALUES (new.id, new.sql_text, new.tables_hint); END",
            "CREATE TRIGGER IF NOT EXISTS query_history_ad AFTER DELETE ON query_history BEGIN"
                    + " INSERT INTO query_history_fts(query_history_fts, rowid, sql_text, tables_hint)"
                    + " VALUES ('delete', old.id, old.sql_text, old.tables_hint); END",
            "CREATE TABLE IF NOT EXISTS saved_query ("
                    + " name TEXT PRIMARY KEY,"
                    + " cid TEXT NOT NULL,"
                    + " schema_name TEXT,"
                    + " engine TEXT,"
                    + " sql_text TEXT NOT NULL,"
                    + " description TEXT,"
                    + " tags TEXT,"
                    + " use_count INTEGER NOT NULL DEFAULT 0,"
                    + " last_used_at INTEGER,"
                    + " created_at INTEGER NOT NULL,"
                    + " updated_at INTEGER NOT NULL,"
                    + " catalog_name TEXT)",
    };

    private static final String ENTRY_COLUMNS = "h.id, h.executed_at, h.query_id, h.cid, h.schema_name, h.engine, h.tables_hint, h.sql_text,"
            + " h.sql_truncated, h.status, h.error_code, h.error_msg, h.elapsed_ms, h.row_count, h.truncated, h.caller, h.session_id, h.catalog_name";

    /** One query_history row; executedAt is epoch seconds. */
    public static final class Entry
    {
        public Long id;
        public long executedAt;
        public String queryId;
        public String cid = "";
        /** A null catalog marks legacy rows. An empty catalog records a session without one. */
        public String catalog;
        public String schema;
        public String engine;
        public String tables;
        public String sql;
        public boolean sqlTruncated;
        public String status;
        public String errorCode;
        public String errorMessage;
        public Long elapsedMs;
        public Long rowCount;
        public boolean truncated;
        public String caller = "human";
        public String sessionId;
    }

    public static final class SavedQuery
    {
        public String name;
        public String cid = "";
        public String catalog;
        public String schema;
        public String engine;
        public String sql;
        public String description;
        public String tags;
        public long useCount;
        public Long lastUsedAt;
        public long createdAt;
        public long updatedAt;
    }

    public static final class TopQuery
    {
        public String cid;
        public String catalog;
        public String schema;
        public String sql;
        public int runs;
        public double score;
        public long lastRunAt;
        public long lastId;
    }

    public static final class TopTable
    {
        public String table;
        public int runs;
        public double score;
    }

    private final Connection connection;

    private BdHistoryStore(Connection connection)
    {
        this.connection = connection;
    }

    public static BdHistoryStore open(Path database)
            throws IOException, SQLException
    {
        Path db = database.toAbsolutePath();
        BdFiles.directory(db.getParent());
        BdFiles.ensureFile(db);
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db);
        try {
            BdHistoryStore store = new BdHistoryStore(connection);
            store.initialize(onNetworkFileSystem(db));
            return store;
        }
        catch (SQLException | RuntimeException e) {
            connection.close();
            throw e;
        }
    }

    private void initialize(boolean networkFileSystem)
            throws SQLException
    {
        try (Statement st = connection.createStatement()) {
            st.execute("PRAGMA busy_timeout = 3000");
            // WAL needs shared memory, which network file systems do not provide reliably
            st.execute("PRAGMA journal_mode = " + (networkFileSystem ? "DELETE" : "WAL"));
            st.execute("BEGIN IMMEDIATE");
            try {
                for (String ddl : SCHEMA) {
                    st.execute(ddl);
                }
                for (String table : List.of("query_history", "saved_query")) {
                    if (!hasColumn(connection, table, "catalog_name")) {
                        st.execute("ALTER TABLE " + table + " ADD COLUMN catalog_name TEXT");
                    }
                }
                List<String> notices = migrateRoundOneTables();
                st.execute("COMMIT");
                notices.forEach(System.err::println);
            }
            catch (SQLException | RuntimeException e) {
                try {
                    st.execute("ROLLBACK");
                }
                catch (SQLException rollbackFailed) {
                    e.addSuppressed(rollbackFailed);
                }
                throw e;
            }
        }
    }

    /** The earlier bd-cli kept history/bookmarks tables; move their rows once and drop them. */
    private List<String> migrateRoundOneTables()
            throws SQLException
    {
        if (tableExists(connection, "history")) {
            boolean hasTruncated = hasColumn(connection, "history", "sql_truncated");
            try (Statement st = connection.createStatement();
                    ResultSet rs = st.executeQuery("SELECT query_id, cid, sql_text, status, row_count, elapsed_ms, executed_at"
                            + (hasTruncated ? ", sql_truncated" : ", 0") + " FROM history ORDER BY id")) {
                while (rs.next()) {
                    Entry entry = new Entry();
                    entry.queryId = blankToNull(rs.getString(1));
                    entry.cid = nullToEmpty(rs.getString(2));
                    entry.sql = rs.getString(3);
                    entry.status = "FINISHED".equals(rs.getString(4)) ? SUCCEEDED : FAILED;
                    entry.rowCount = rs.getLong(5);
                    entry.elapsedMs = rs.getLong(6);
                    entry.executedAt = rs.getLong(7);
                    entry.sqlTruncated = rs.getInt(8) != 0;
                    insert(connection, entry);
                }
            }
            try (Statement st = connection.createStatement()) {
                st.execute("DROP TRIGGER IF EXISTS history_ai");
                st.execute("DROP TRIGGER IF EXISTS history_ad");
                st.execute("DROP TABLE IF EXISTS history_fts");
                st.execute("DROP TABLE history");
            }
        }
        if (!tableExists(connection, "bookmarks")) {
            return List.of();
        }
        List<String> notices = new ArrayList<>();
        try (Statement st = connection.createStatement()) {
            // First reserve every original name. A newer legacy edit owns its SQL and routing together.
            st.execute("INSERT INTO saved_query (name, cid, sql_text, description, created_at, updated_at)"
                    + " SELECT name, cid, sql_text, NULLIF(description, ''), updated_at, updated_at FROM bookmarks WHERE true"
                    + " ON CONFLICT(name) DO UPDATE SET cid = excluded.cid, sql_text = excluded.sql_text, description = excluded.description,"
                    + " catalog_name = NULL, schema_name = NULL, engine = NULL, updated_at = excluded.updated_at"
                    + " WHERE excluded.updated_at > saved_query.updated_at");

            // Old clients timestamped changes in whole seconds, so tied writes have no reliable ordering.
            try (ResultSet rs = st.executeQuery("SELECT b.name, b.cid, b.sql_text, NULLIF(b.description, ''), b.updated_at"
                    + " FROM bookmarks b JOIN saved_query s ON s.name = b.name AND s.updated_at = b.updated_at"
                    + " WHERE b.cid IS NOT s.cid OR b.sql_text IS NOT s.sql_text OR NULLIF(b.description, '') IS NOT s.description"
                    + " OR s.catalog_name IS NOT NULL OR s.schema_name IS NOT NULL ORDER BY b.name");
                    PreparedStatement copy = connection.prepareStatement("INSERT INTO saved_query (name, cid, sql_text, description, created_at, updated_at)"
                            + " SELECT ?, cid, sql_text, NULLIF(description, ''), updated_at, updated_at FROM bookmarks WHERE name = ?")) {
                while (rs.next()) {
                    String original = rs.getString(1);
                    long updated = rs.getLong(5);
                    String base = original + "-legacy-" + updated;
                    String candidate;
                    for (int suffix = 1; ; suffix++) {
                        candidate = suffix == 1 ? base : base + "-" + suffix;
                        Optional<SavedQuery> existing = saved(candidate);
                        if (existing.isEmpty()) {
                            copy.setString(1, candidate);
                            copy.setString(2, original);
                            copy.executeUpdate();
                            break;
                        }
                        SavedQuery previous = existing.get();
                        if (previous.updatedAt == updated && previous.catalog == null && previous.schema == null
                                && previous.cid.equals(rs.getString(2)) && previous.sql.equals(rs.getString(3))
                                && Objects.equals(previous.description, rs.getString(4))) {
                            break;
                        }
                    }
                    notices.add("同秒保存的书签「" + original + "」有两个版本，旧版副本名为「" + candidate + "」。");
                }
            }
            st.execute("DROP TABLE bookmarks");
        }
        return notices;
    }

    private static boolean tableExists(Connection connection, String table)
            throws SQLException
    {
        try (PreparedStatement ps = connection.prepareStatement("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean hasColumn(Connection connection, String table, String column)
            throws SQLException
    {
        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rs.next()) {
                if (column.equalsIgnoreCase(rs.getString("name"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean onNetworkFileSystem(Path db)
    {
        try {
            String type = Files.getFileStore(db).type().toLowerCase(Locale.ROOT);
            return type.startsWith("nfs") || type.startsWith("cifs") || type.startsWith("smb") || type.contains("sshfs") || type.contains("fuse");
        }
        catch (IOException e) {
            return false;
        }
    }

    /** Stores the entry (SQL capped at 64 KB, marked sql_truncated) and returns its id. */
    public long record(Entry entry)
            throws SQLException
    {
        long id = insert(connection, entry);
        if (id % PRUNE_EVERY == 0) {
            prune(System.currentTimeMillis() / 1000);
        }
        return id;
    }

    private static long insert(Connection connection, Entry entry)
            throws SQLException
    {
        String text = entry.sql.strip();
        String stored = BdSqlText.truncateUtf8(text, MAX_SQL_BYTES);
        try (PreparedStatement ps = connection.prepareStatement("INSERT INTO query_history (executed_at, query_id, cid, schema_name, engine,"
                + " tables_hint, sql_text, sql_hash, sql_truncated, status, error_code, error_msg, elapsed_ms, row_count, truncated, caller,"
                + " session_id, catalog_name) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setLong(1, entry.executedAt);
            setNullable(ps, 2, blankToNull(entry.queryId));
            ps.setString(3, nullToEmpty(entry.cid));
            setNullable(ps, 4, blankToNull(entry.schema));
            setNullable(ps, 5, blankToNull(entry.engine));
            setNullable(ps, 6, blankToNull(entry.tables != null ? entry.tables : BdSqlText.tablesHint(text)));
            ps.setString(7, stored);
            ps.setString(8, BdSqlText.hash(text));
            ps.setInt(9, entry.sqlTruncated || stored.length() < text.length() ? 1 : 0);
            ps.setString(10, entry.status);
            setNullable(ps, 11, blankToNull(entry.errorCode));
            setNullable(ps, 12, entry.errorMessage == null ? null : abbreviate(entry.errorMessage, MAX_ERROR_CHARS));
            setNullable(ps, 13, entry.elapsedMs);
            setNullable(ps, 14, entry.rowCount);
            ps.setInt(15, entry.truncated ? 1 : 0);
            ps.setString(16, entry.caller == null ? "human" : entry.caller);
            setNullable(ps, 17, blankToNull(entry.sessionId));
            setNullable(ps, 18, entry.catalog);
            ps.executeUpdate();
        }
        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery("SELECT last_insert_rowid()")) {
            rs.next();
            return rs.getLong(1);
        }
    }

    /** Keeps the newest KEEP_ROWS rows that are at most 90 days old. */
    void prune(long nowEpochSeconds)
            throws SQLException
    {
        prune(nowEpochSeconds, KEEP_ROWS);
    }

    void prune(long nowEpochSeconds, int keepRows)
            throws SQLException
    {
        try (PreparedStatement ps = connection.prepareStatement("DELETE FROM query_history WHERE executed_at < ?"
                + " OR id <= (SELECT id FROM query_history ORDER BY id DESC LIMIT 1 OFFSET ?)")) {
            ps.setLong(1, nowEpochSeconds - KEEP_SECONDS);
            ps.setInt(2, keepRows);
            ps.executeUpdate();
        }
    }

    /**
     * Newest entries first. cid matches "30" and "c30" alike; status is ok (succeeded) or fail (failed or
     * canceled); search words match SQL text and table hints through the FTS5 index.
     */
    public List<Entry> list(Optional<String> cid, Optional<String> status, Optional<String> search, int limit)
            throws SQLException
    {
        StringBuilder sql = new StringBuilder("SELECT ").append(ENTRY_COLUMNS).append(" FROM query_history h");
        List<Object> parameters = new ArrayList<>();
        List<String> conditions = new ArrayList<>();
        if (search.isPresent()) {
            String match = ftsPhrases(search.get());
            if (match.isEmpty()) {
                return List.of();
            }
            sql.append(" JOIN query_history_fts f ON f.rowid = h.id");
            conditions.add("query_history_fts MATCH ?");
            parameters.add(match);
        }
        if (cid.isPresent()) {
            conditions.add("h.cid IN (?, ?)");
            parameters.add(cid.get());
            parameters.add(normalizeCid(cid.get()));
        }
        if (status.isPresent()) {
            conditions.add(statusCondition(status.get()));
        }
        if (!conditions.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", conditions));
        }
        sql.append(" ORDER BY h.executed_at DESC, h.id DESC LIMIT ?");
        parameters.add(limit);
        return queryEntries(sql.toString(), parameters);
    }

    private static String statusCondition(String status)
    {
        switch (status.toLowerCase(Locale.ROOT)) {
            case "ok":
            case "succeeded":
                return "h.status = 'SUCCEEDED'";
            case "fail":
            case "failed":
                return "h.status IN ('FAILED', 'CANCELED')";
            default:
                throw new IllegalArgumentException("--status 只支持 ok 或 fail");
        }
    }

    public Optional<Entry> get(long id)
            throws SQLException
    {
        List<Entry> found = queryEntries("SELECT " + ENTRY_COLUMNS + " FROM query_history h WHERE h.id = ?", List.of(id));
        return found.stream().findFirst();
    }

    public Optional<Entry> latest()
            throws SQLException
    {
        return queryEntries("SELECT " + ENTRY_COLUMNS + " FROM query_history h ORDER BY h.id DESC LIMIT 1", List.of()).stream().findFirst();
    }

    /** Successful SQL ranked by frequency x recency within the last {@code days}. */
    public List<TopQuery> topQueries(Optional<String> cid, Optional<String> table, int days, int limit, long nowEpochSeconds)
            throws SQLException
    {
        Map<List<String>, TopQuery> groups = new LinkedHashMap<>();
        for (Entry entry : rankingWindow(cid, days, nowEpochSeconds)) {
            if (table.isPresent() && !mentionsTable(entry.tables, table.get())) {
                continue;
            }
            List<String> key = Arrays.asList(entry.cid, entry.catalog, nullToEmpty(entry.schema), BdSqlText.hash(entry.sql));
            TopQuery top = groups.get(key);
            if (top == null) {
                // rows arrive newest first: the first one is the latest run
                top = new TopQuery();
                top.cid = entry.cid;
                top.catalog = entry.catalog;
                top.schema = entry.schema;
                top.sql = entry.sql;
                top.lastRunAt = entry.executedAt;
                top.lastId = entry.id;
                groups.put(key, top);
            }
            top.runs++;
            top.score += decay(entry.executedAt, nowEpochSeconds);
        }
        return ranked(new ArrayList<>(groups.values()), limit, top -> top.score);
    }

    /** Tables of successful queries ranked by frequency x recency within the last {@code days}. */
    public List<TopTable> topTables(Optional<String> cid, int days, int limit, long nowEpochSeconds)
            throws SQLException
    {
        Map<String, TopTable> tables = new LinkedHashMap<>();
        for (Entry entry : rankingWindow(cid, days, nowEpochSeconds)) {
            if (entry.tables == null) {
                continue;
            }
            for (String name : entry.tables.split(",")) {
                if (name.isBlank()) {
                    continue;
                }
                TopTable top = tables.computeIfAbsent(name, key -> {
                    TopTable t = new TopTable();
                    t.table = key;
                    return t;
                });
                top.runs++;
                top.score += decay(entry.executedAt, nowEpochSeconds);
            }
        }
        return ranked(new ArrayList<>(tables.values()), limit, top -> top.score);
    }

    private List<Entry> rankingWindow(Optional<String> cid, int days, long nowEpochSeconds)
            throws SQLException
    {
        StringBuilder sql = new StringBuilder("SELECT ").append(ENTRY_COLUMNS)
                .append(" FROM query_history h WHERE h.status = 'SUCCEEDED' AND h.sql_truncated = 0 AND h.executed_at >= ?");
        List<Object> parameters = new ArrayList<>();
        parameters.add(nowEpochSeconds - days * 86_400L);
        if (cid.isPresent()) {
            sql.append(" AND h.cid IN (?, ?)");
            parameters.add(cid.get());
            parameters.add(normalizeCid(cid.get()));
        }
        sql.append(" ORDER BY h.executed_at DESC, h.id DESC LIMIT ").append(RANKING_WINDOW);
        return queryEntries(sql.toString(), parameters);
    }

    private static double decay(long executedAt, long now)
    {
        double ageDays = Math.max(0, now - executedAt) / 86_400.0;
        return Math.pow(0.5, ageDays / HALF_LIFE_DAYS);
    }

    private static <T> List<T> ranked(List<T> items, int limit, ToDoubleFunction<T> score)
    {
        items.sort(Comparator.comparingDouble(score).reversed());
        return items.size() > limit ? new ArrayList<>(items.subList(0, limit)) : items;
    }

    static boolean mentionsTable(String tablesHint, String table)
    {
        if (tablesHint == null) {
            return false;
        }
        String wanted = table.toLowerCase(Locale.ROOT);
        return Arrays.stream(tablesHint.split(","))
                .anyMatch(name -> name.equals(wanted) || name.endsWith("." + wanted));
    }

    /** Inserts or replaces the saved query; its use count and creation time survive a replacement. */
    public void save(SavedQuery query, long nowEpochSeconds)
            throws SQLException
    {
        try (PreparedStatement ps = connection.prepareStatement("INSERT INTO saved_query (name, cid, schema_name, engine, sql_text, description,"
                + " tags, use_count, last_used_at, created_at, updated_at, catalog_name) VALUES (?, ?, ?, ?, ?, ?, ?, 0, NULL, ?, ?, ?)"
                + " ON CONFLICT(name) DO UPDATE SET cid = excluded.cid, schema_name = excluded.schema_name, engine = excluded.engine,"
                + " sql_text = excluded.sql_text, description = excluded.description, tags = excluded.tags, updated_at = excluded.updated_at,"
                + " catalog_name = excluded.catalog_name")) {
            ps.setString(1, query.name);
            ps.setString(2, nullToEmpty(query.cid));
            setNullable(ps, 3, blankToNull(query.schema));
            setNullable(ps, 4, blankToNull(query.engine));
            ps.setString(5, query.sql.strip());
            setNullable(ps, 6, blankToNull(query.description));
            setNullable(ps, 7, blankToNull(query.tags));
            ps.setLong(8, nowEpochSeconds);
            ps.setLong(9, nowEpochSeconds);
            setNullable(ps, 10, query.catalog);
            ps.executeUpdate();
        }
    }

    public Optional<SavedQuery> saved(String name)
            throws SQLException
    {
        return savedQueries(Optional.of(name)).stream().findFirst();
    }

    public List<SavedQuery> savedQueries()
            throws SQLException
    {
        return savedQueries(Optional.empty());
    }

    private List<SavedQuery> savedQueries(Optional<String> name)
            throws SQLException
    {
        String sql = "SELECT name, cid, schema_name, engine, sql_text, description, tags, use_count, last_used_at, created_at, updated_at, catalog_name"
                + " FROM saved_query" + (name.isPresent() ? " WHERE name = ?" : "") + " ORDER BY use_count DESC, name";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            if (name.isPresent()) {
                ps.setString(1, name.get());
            }
            List<SavedQuery> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    SavedQuery q = new SavedQuery();
                    q.name = rs.getString(1);
                    q.cid = rs.getString(2);
                    q.schema = rs.getString(3);
                    q.engine = rs.getString(4);
                    q.sql = rs.getString(5);
                    q.description = rs.getString(6);
                    q.tags = rs.getString(7);
                    q.useCount = rs.getLong(8);
                    q.lastUsedAt = nullableLong(rs, 9);
                    q.createdAt = rs.getLong(10);
                    q.updatedAt = rs.getLong(11);
                    q.catalog = rs.getString(12);
                    out.add(q);
                }
            }
            return out;
        }
    }

    public void markUsed(String name, long nowEpochSeconds)
            throws SQLException
    {
        try (PreparedStatement ps = connection.prepareStatement("UPDATE saved_query SET use_count = use_count + 1, last_used_at = ? WHERE name = ?")) {
            ps.setLong(1, nowEpochSeconds);
            ps.setString(2, name);
            ps.executeUpdate();
        }
    }

    /** Saved queries plus successful history (for a new machine or a stateless container). */
    public void exportTo(Path file, long nowEpochSeconds)
            throws IOException, SQLException
    {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("format", EXPORT_FORMAT);
        root.put("version", 1);
        root.put("exportedAt", nowEpochSeconds);
        root.set("savedQueries", MAPPER.valueToTree(savedQueries()));
        List<Entry> successful = queryEntries("SELECT " + ENTRY_COLUMNS + " FROM query_history h WHERE h.status = 'SUCCEEDED' AND h.sql_truncated = 0"
                + " ORDER BY h.executed_at DESC, h.id DESC LIMIT " + KEEP_ROWS, List.of());
        root.set("history", MAPPER.valueToTree(successful));
        BdFiles.writeString(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
    }

    /** Merges an export: newer saved queries win, history rows already present are skipped. Returns {saved, history}. */
    public int[] importFrom(Path file)
            throws IOException, SQLException
    {
        JsonNode root;
        try {
            root = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        }
        catch (IOException e) {
            throw new IOException("无法读取导入文件 " + file + "：" + e.getMessage(), e);
        }
        if (root == null || !EXPORT_FORMAT.equals(root.path("format").asText())) {
            throw new IOException("不是 bd-cli history export 导出的文件：" + file);
        }
        int saved = 0;
        int history = 0;
        try (Statement st = connection.createStatement()) {
            st.execute("BEGIN IMMEDIATE");
            try {
                for (JsonNode node : array(root.path("savedQueries"))) {
                    if (importSaved(node)) {
                        saved++;
                    }
                }
                for (JsonNode node : array(root.path("history"))) {
                    if (importHistory(node)) {
                        history++;
                    }
                }
                st.execute("COMMIT");
            }
            catch (SQLException | RuntimeException e) {
                st.execute("ROLLBACK");
                throw e;
            }
        }
        return new int[] {saved, history};
    }

    private boolean importSaved(JsonNode node)
            throws SQLException
    {
        String name = text(node, "name");
        String sql = text(node, "sql");
        if (name == null || sql == null) {
            return false;
        }
        long updatedAt = node.path("updatedAt").asLong();
        Optional<SavedQuery> existing = saved(name);
        if (existing.isPresent() && existing.get().updatedAt >= updatedAt) {
            return false;
        }
        try (PreparedStatement ps = connection.prepareStatement("INSERT OR REPLACE INTO saved_query (name, cid, schema_name, engine, sql_text,"
                + " description, tags, use_count, last_used_at, created_at, updated_at, catalog_name) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, name);
            ps.setString(2, nullToEmpty(text(node, "cid")));
            setNullable(ps, 3, text(node, "schema"));
            setNullable(ps, 4, text(node, "engine"));
            ps.setString(5, sql);
            setNullable(ps, 6, text(node, "description"));
            setNullable(ps, 7, text(node, "tags"));
            ps.setLong(8, Math.max(node.path("useCount").asLong(), existing.map(q -> q.useCount).orElse(0L)));
            setNullable(ps, 9, node.hasNonNull("lastUsedAt") ? node.get("lastUsedAt").asLong() : null);
            ps.setLong(10, existing.map(q -> q.createdAt).orElse(node.path("createdAt").asLong(updatedAt)));
            ps.setLong(11, updatedAt);
            setNullable(ps, 12, text(node, "catalog"));
            ps.executeUpdate();
        }
        return true;
    }

    private boolean importHistory(JsonNode node)
            throws SQLException
    {
        String sql = text(node, "sql");
        String status = text(node, "status");
        if (sql == null || status == null || !node.has("executedAt")) {
            return false;
        }
        Entry entry = new Entry();
        entry.executedAt = node.get("executedAt").asLong();
        entry.queryId = text(node, "queryId");
        entry.cid = nullToEmpty(text(node, "cid"));
        entry.catalog = text(node, "catalog");
        entry.schema = text(node, "schema");
        entry.engine = text(node, "engine");
        entry.tables = text(node, "tables");
        entry.sql = sql;
        entry.sqlTruncated = node.path("sqlTruncated").asBoolean();
        entry.status = status;
        entry.errorCode = text(node, "errorCode");
        entry.errorMessage = text(node, "errorMessage");
        entry.elapsedMs = node.hasNonNull("elapsedMs") ? node.get("elapsedMs").asLong() : null;
        entry.rowCount = node.hasNonNull("rowCount") ? node.get("rowCount").asLong() : null;
        entry.truncated = node.path("truncated").asBoolean();
        entry.caller = Optional.ofNullable(text(node, "caller")).orElse("human");
        entry.sessionId = text(node, "sessionId");
        try (PreparedStatement ps = connection.prepareStatement("SELECT 1 FROM query_history WHERE executed_at = ? AND sql_hash = ? AND cid = ?"
                + " AND IFNULL(query_id, '') = ? AND catalog_name IS ?")) {
            ps.setLong(1, entry.executedAt);
            ps.setString(2, BdSqlText.hash(entry.sql.strip()));
            ps.setString(3, entry.cid);
            ps.setString(4, nullToEmpty(entry.queryId));
            setNullable(ps, 5, entry.catalog);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return false;
                }
            }
        }
        insert(connection, entry);
        return true;
    }

    private static List<JsonNode> array(JsonNode node)
    {
        List<JsonNode> items = new ArrayList<>();
        if (node instanceof ArrayNode) {
            node.forEach(items::add);
        }
        return items;
    }

    private static String text(JsonNode node, String field)
    {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private List<Entry> queryEntries(String sql, List<Object> parameters)
            throws SQLException
    {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.size(); i++) {
                ps.setObject(i + 1, parameters.get(i));
            }
            List<Entry> out = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Entry entry = new Entry();
                    entry.id = rs.getLong(1);
                    entry.executedAt = rs.getLong(2);
                    entry.queryId = rs.getString(3);
                    entry.cid = rs.getString(4);
                    entry.schema = rs.getString(5);
                    entry.engine = rs.getString(6);
                    entry.tables = rs.getString(7);
                    entry.sql = rs.getString(8);
                    entry.sqlTruncated = rs.getInt(9) != 0;
                    entry.status = rs.getString(10);
                    entry.errorCode = rs.getString(11);
                    entry.errorMessage = rs.getString(12);
                    entry.elapsedMs = nullableLong(rs, 13);
                    entry.rowCount = nullableLong(rs, 14);
                    entry.truncated = rs.getInt(15) != 0;
                    entry.caller = rs.getString(16);
                    entry.sessionId = rs.getString(17);
                    entry.catalog = rs.getString(18);
                    out.add(entry);
                }
            }
            return out;
        }
    }

    /** Each word becomes an FTS5 phrase, so dots, dashes, quotes and words such as NOT are plain text. */
    static String ftsPhrases(String words)
    {
        return Arrays.stream(words.trim().split("\\s+"))
                .filter(word -> word.codePoints().anyMatch(Character::isLetterOrDigit))
                .map(word -> "\"" + word.replace("\"", "\"\"") + "\"")
                .collect(Collectors.joining(" "));
    }

    /** "c30" and "30" name the same datasource. */
    static String normalizeCid(String cid)
    {
        String value = cid.strip();
        return value.matches("[cC]\\d+") ? value.substring(1) : value;
    }

    private static Long nullableLong(ResultSet rs, int column)
            throws SQLException
    {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    private static void setNullable(PreparedStatement ps, int index, Object value)
            throws SQLException
    {
        if (value == null) {
            ps.setNull(index, Types.NULL);
        }
        else {
            ps.setObject(index, value);
        }
    }

    private static String blankToNull(String value)
    {
        return value == null || value.isBlank() ? null : value;
    }

    private static String nullToEmpty(String value)
    {
        return value == null ? "" : value;
    }

    private static String abbreviate(String text, int maxChars)
    {
        return text.length() <= maxChars ? text : text.substring(0, maxChars) + "…";
    }

    @Override
    public void close()
            throws SQLException
    {
        connection.close();
    }
}
