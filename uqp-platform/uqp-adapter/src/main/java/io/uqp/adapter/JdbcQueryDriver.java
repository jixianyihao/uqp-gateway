package io.uqp.adapter;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLDataException;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * JDBC engine driver for MySQL, Doris (through the MySQL driver) and ClickHouse (official driver). One HikariCP pool
 * per {@code cid}; a changed connection gets a new pool and the old one closes once its running queries end.
 * Rows are streamed from the database, so a result is never held whole. A connection that ran anything other than a
 * plain read is rolled back and discarded, so no transaction or session state reaches the next query.
 */
public final class JdbcQueryDriver
        implements QueryEngineDriver
{
    private static final Logger log = LoggerFactory.getLogger(JdbcQueryDriver.class);
    private static final int FETCH_SIZE = 1_000;
    private static final Pattern RESOURCE_TRACE_ID = Pattern.compile("[0-9]{8}_[0-9]{6}_[0-9]{5}_[a-z0-9]+x[0-9]+");
    /** Statements that only read and leave no state on the connection. */
    private static final Set<String> READ_KEYWORDS = Set.of("SELECT", "WITH", "SHOW", "DESC", "DESCRIBE", "EXPLAIN", "VALUES", "TABLE");
    private static final List<String> ALLOWED_JDBC_PREFIXES = List.of(
            "jdbc:mysql://",
            "jdbc:mariadb://",
            "jdbc:clickhouse://",
            "jdbc:ch://");
    private static final Set<String> FORBIDDEN_JDBC_PARAMS = Set.of(
            "allowloadlocalinfile",
            "allowurlinlocalinfile",
            "allowloadlocalinfileinpath",
            "autodeserialize",
            "queryinterceptors",
            "statementinterceptors",
            "exceptioninterceptors",
            "detectcustomcollations",
            "allowmultiqueries",
            "socketfactory",
            "localfile",
            "custom_http_params");
    private static final Set<String> ALLOWED_TEST_H2_PARAMS = Set.of(
            "db_close_delay",
            "trace_level_system_out",
            "mode");

    /** How the driver behind a JDBC URL names the default database and streams rows. */
    enum Dialect
    {
        /** MySQL, MariaDB and Doris: the database is the JDBC catalog; rows stream with fetch size Integer.MIN_VALUE. */
        MYSQL,
        /** Official ClickHouse driver: the database is the JDBC schema; results stream over HTTP. */
        CLICKHOUSE,
        OTHER;

        static Dialect of(String jdbcUrl)
        {
            String url = jdbcUrl == null ? "" : jdbcUrl.toLowerCase(Locale.ENGLISH);
            if (url.startsWith("jdbc:mysql:") || url.startsWith("jdbc:mariadb:")) {
                return MYSQL;
            }
            if (url.startsWith("jdbc:clickhouse:") || url.startsWith("jdbc:ch:")) {
                return CLICKHOUSE;
            }
            return OTHER;
        }

        String database(Connection conn)
                throws SQLException
        {
            return this == MYSQL ? conn.getCatalog() : conn.getSchema();
        }

        void useDatabase(Connection conn, String database)
                throws SQLException
        {
            if (this == MYSQL) {
                conn.setCatalog(database);
            }
            else {
                conn.setSchema(database);
            }
        }

        int fetchSize()
        {
            // MySQL Connector/J streams rows only with Integer.MIN_VALUE; the others take a normal fetch size
            return this == MYSQL ? Integer.MIN_VALUE : FETCH_SIZE;
        }
    }

    private final boolean forceReadOnly;
    private final boolean resourceTrace;
    private final boolean allowTestH2;
    private final int maxPoolSize;
    private final Map<String, Pool> pools = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> cidLocks = new ConcurrentHashMap<>();
    private final Map<String, Statement> activeStatements = new ConcurrentHashMap<>();

    public JdbcQueryDriver(boolean forceReadOnly, int maxPoolSize)
    {
        this(forceReadOnly, maxPoolSize, false, false);
    }

    JdbcQueryDriver(boolean forceReadOnly, int maxPoolSize, boolean resourceTrace)
    {
        this(forceReadOnly, maxPoolSize, resourceTrace, false);
    }

    private JdbcQueryDriver(boolean forceReadOnly, int maxPoolSize, boolean resourceTrace, boolean allowTestH2)
    {
        this.forceReadOnly = forceReadOnly;
        this.maxPoolSize = Math.max(1, maxPoolSize);
        this.resourceTrace = resourceTrace;
        this.allowTestH2 = allowTestH2;
    }

    // visible for H2-backed unit tests only
    static JdbcQueryDriver forTesting(boolean forceReadOnly, int maxPoolSize)
    {
        return new JdbcQueryDriver(forceReadOnly, maxPoolSize, false, true);
    }

    @Override
    public String kind()
    {
        return "DB";
    }

    @Override
    public void execute(ExecutionRequest req, ConnectionCache.ConnectionSpec spec, ResultSink sink)
    {
        ResultDelivery delivery = new ResultDelivery(sink);
        Pool pool;
        try {
            pool = acquirePool(spec);
        }
        catch (RuntimeException e) {
            log.warn("Cannot open a JDBC pool for cid={}: {}", spec.cid(), e.toString());
            sink.onFailed("JDBC_EXECUTION_ERROR", messageOf(e));
            return;
        }
        try {
            run(pool, req, Dialect.of(spec.jdbcUrl()), delivery);
        }
        catch (Exception e) {
            if (delivery.completed) {
                log.warn("JDBC error after query {} delivered its result on cid={}", req.queryId(), req.cid(), e);
            }
            else if (e instanceof SQLTimeoutException) {
                sink.onFailed("EXCEEDED_TIME_LIMIT", "查询超过最长运行时间 " + req.maxRunTimeSec() + " 秒，已取消");
            }
            else {
                if (!sink.isCancelled()) {
                    log.warn("JDBC query {} failed on cid={}: {}", req.queryId(), req.cid(), e.getMessage());
                }
                sink.onFailed("JDBC_EXECUTION_ERROR", messageOf(e));
            }
        }
        finally {
            pool.release();
        }
    }

    @Override
    public void cancel(String queryId)
    {
        Statement st = activeStatements.get(queryId);
        if (st != null) {
            cancelQuietly(st);
        }
    }

    private void run(Pool pool, ExecutionRequest req, Dialect dialect, ResultDelivery delivery)
            throws SQLException
    {
        Connection conn = pool.ds.getConnection();
        boolean reusable = false;
        try {
            if (delivery.sink.isCancelled()) {
                reusable = true;
                return;
            }
            boolean readOnlyConfigured = true;
            try {
                conn.setReadOnly(forceReadOnly || req.readOnly());
            }
            catch (SQLException ignored) {
                // The read-only database account still applies. Discard a connection whose state is uncertain.
                readOnlyConfigured = false;
            }
            String schema = req.schema() == null || req.schema().isBlank() ? null : req.schema().trim();
            String previous = null;
            if (schema != null) {
                previous = dialect.database(conn);
                dialect.useDatabase(conn, schema);
            }
            boolean resultSet = runStatement(conn, dialect, req, delivery);
            reusable = resultSet && readOnlyConfigured && isPlainRead(req.sql())
                    && (schema == null || restoreDatabase(conn, dialect, previous));
        }
        finally {
            if (reusable) {
                conn.close();
            }
            else {
                // Eviction takes ownership of this checked-out connection, including its physical close.
                discard(pool, conn);
            }
        }
    }

    /** Runs the statement; returns whether it produced a result set (false for an update count or an early stop). */
    private boolean runStatement(Connection conn, Dialect dialect, ExecutionRequest req, ResultDelivery delivery)
            throws SQLException
    {
        boolean prepared = req.params() != null && !req.params().isEmpty();
        String sql = req.sql();
        boolean traced = resourceTrace && dialect == Dialect.MYSQL
                && (RESOURCE_TRACE_ID.matcher(req.queryId()).matches() || AdapterServer.OWNER_QUERY_ID.matcher(req.queryId()).matches());
        if (traced) {
            // Only platform-generated identifiers may enter the backend's audit marker.
            // Keep it first so an exporter can distinguish it from comments in the user's SQL.
            sql = "/*uqp:" + req.queryId() + "*/ " + sql;
        }
        try (Statement st = prepared ? conn.prepareStatement(sql) : conn.createStatement()) {
            activeStatements.put(req.queryId(), st);
            try {
                // a cancel that arrived before the statement was registered
                if (delivery.sink.isCancelled()) {
                    return false;
                }
                configure(st, req, dialect);
                boolean hasResultSet;
                if (st instanceof PreparedStatement ps) {
                    for (int i = 0; i < req.params().size(); i++) {
                        ps.setObject(i + 1, req.params().get(i));
                    }
                    hasResultSet = ps.execute();
                }
                else {
                    hasResultSet = st.execute(sql);
                }
                if (traced) {
                    delivery.sink.onJdbcTraceId(req.queryId());
                }
                if (dialect == Dialect.CLICKHOUSE) {
                    captureClickHouseQueryId(st, delivery.sink);
                }
                return readResult(st, hasResultSet, delivery) && hasResultSet;
            }
            finally {
                activeStatements.remove(req.queryId(), st);
            }
        }
    }

    private static void captureClickHouseQueryId(Statement statement, ResultSink sink)
    {
        // This JDBC statement is private to this execution. The v2 driver sends this ID with the SQL;
        // its HTTP query statistics are private, so the ID is the link to the server's query_log.
        try {
            if (statement.isWrapperFor(com.clickhouse.jdbc.StatementImpl.class)) {
                String id = statement.unwrap(com.clickhouse.jdbc.StatementImpl.class).getLastQueryId();
                if (id != null && !id.isBlank()) {
                    sink.onBackendQueryId(id);
                }
            }
        }
        catch (SQLException e) {
            // Optional driver metadata must not turn a successfully executed query into a failure.
            log.debug("ClickHouse JDBC query ID is unavailable (SQL state {})", e.getSQLState());
        }
    }

    private static void configure(Statement st, ExecutionRequest req, Dialect dialect)
            throws SQLException
    {
        if (req.maxRunTimeSec() > 0) {
            st.setQueryTimeout(req.maxRunTimeSec());
        }
        if (req.maxRows() > 0) {
            st.setMaxRows((int) Math.min(req.maxRows() + 1, Integer.MAX_VALUE));
        }
        try {
            st.setFetchSize(dialect.fetchSize());
        }
        catch (SQLException ignored) {
            // fetch size is a hint
        }
    }

    /** Returns false when the sink stopped the query early. */
    private static boolean readResult(Statement st, boolean hasResultSet, ResultDelivery delivery)
            throws SQLException
    {
        ResultSink sink = delivery.sink;
        if (!hasResultSet) {
            sink.onColumns(List.of(new ColumnDef("rows_affected", TrinoType.BIGINT)));
            if (sink.onRow(List.of((long) st.getUpdateCount()))) {
                delivery.finish();
                return true;
            }
            return false;
        }
        try (ResultSet rs = st.getResultSet()) {
            ResultSetMetaData md = rs.getMetaData();
            int count = md.getColumnCount();
            boolean[] mysqlTimes = new boolean[count];
            List<ColumnDef> columns = new ArrayList<>(count);
            for (int i = 1; i <= count; i++) {
                int jdbcType = md.getColumnType(i);
                TrinoType type;
                if (jdbcType == Types.TIME && md instanceof com.mysql.cj.jdbc.result.ResultSetMetaData mysql) {
                    // Connector/J reports getScale() = 0 for TIME. The MySQL field carries the declared precision.
                    type = TrinoType.time(mysql.getFields()[i - 1].getDecimals());
                    mysqlTimes[i - 1] = true;
                }
                else {
                    type = TrinoType.fromJdbc(jdbcType, precision(md, i), scale(md, i), signed(md, i));
                }
                columns.add(new ColumnDef(md.getColumnLabel(i), type));
            }
            sink.onColumns(columns);
            while (rs.next()) {
                List<Object> row = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    Object value = mysqlTimes[i] ? readMysqlTime(rs, i + 1) : rs.getObject(i + 1);
                    row.add(columns.get(i).type().encode(value));
                }
                if (!sink.onRow(row)) {
                    // stop the server side first, so closing a streaming result does not read the rest
                    cancelQuietly(st);
                    return false;
                }
            }
            delivery.finish();
            return true;
        }
    }

    /** An update count or the full row stream was accepted before JDBC resource cleanup starts. */
    private static final class ResultDelivery
    {
        final ResultSink sink;
        final long startNs = System.nanoTime();
        boolean completed;

        ResultDelivery(ResultSink sink)
        {
            this.sink = sink;
        }

        void finish()
        {
            completed = true;
            sink.onCompleted(elapsedMs(startNs));
        }
    }

    private static LocalTime readMysqlTime(ResultSet rs, int column)
            throws SQLException
    {
        byte[] raw = rs.getBytes(column);
        if (raw == null) {
            return null;
        }
        // Connector/J can drop the sign of negative durations in getString(). The first byte is '-' in a
        // text row or 1 in a binary row. Binary midnight can have an empty payload.
        boolean negative = raw.length > 0 && (raw[0] == '-' || raw[0] == 1);
        if (!negative) {
            try {
                return LocalTime.parse(rs.getString(column));
            }
            catch (DateTimeParseException ignored) {
                // MySQL TIME also holds durations of 24 hours and longer.
            }
        }
        throw new SQLDataException("第 " + column + " 列的时长超出 Trino TIME 的一天范围，请用 CAST(... AS CHAR) 返回原值", "22007");
    }

    /**
     * Whether a statement only reads: its first keyword (after blanks, comments and parentheses) is SELECT, WITH,
     * SHOW, DESC(RIBE), EXPLAIN, VALUES or TABLE. Executable comments, line-continued comments, C++ comments and
     * nested or unclosed block comments fail closed.
     */
    static boolean isPlainRead(String sql)
    {
        int i = 0;
        int n = sql == null ? 0 : sql.length();
        while (i < n) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c) || c == '(') {
                i++;
            }
            else if (c == '#') {
                int end = sql.indexOf('\n', i);
                i = end < 0 ? n : end + 1;
            }
            else if (c == '-' && sql.startsWith("--", i)) {
                int j = i + 2;
                while (j < n && sql.charAt(j) != '\n' && sql.charAt(j) != '\r') {
                    j++;
                }
                if (j < n) {
                    if (j > i + 2 && sql.charAt(j - 1) == '\\') {
                        return false;
                    }
                    i = (sql.charAt(j) == '\r' && j + 1 < n && sql.charAt(j + 1) == '\n') ? j + 2 : j + 1;
                }
                else {
                    i = n;
                }
            }
            else if (c == '/' && sql.startsWith("//", i)) {
                return false;
            }
            else if (sql.startsWith("/*", i)) {
                if (sql.startsWith("/*!", i) || sql.startsWith("/*M!", i) || sql.startsWith("/*m!", i)) {
                    return false;
                }
                int j = i + 2;
                int close = -1;
                while (j + 1 < n) {
                    if (sql.charAt(j) == '/' && sql.charAt(j + 1) == '*') {
                        return false;
                    }
                    if (sql.charAt(j) == '*' && sql.charAt(j + 1) == '/') {
                        close = j + 2;
                        break;
                    }
                    j++;
                }
                if (close < 0) {
                    return false;
                }
                i = close;
            }
            else {
                int start = i;
                while (i < n && Character.isLetter(sql.charAt(i))) {
                    i++;
                }
                return READ_KEYWORDS.contains(sql.substring(start, i).toUpperCase(Locale.ENGLISH));
            }
        }
        return false;
    }

    /** Validates production JDBC URLs: strict allowed driver schemes and forbidden dangerous parameters. */
    static void validateJdbcUrl(String jdbcUrl)
    {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalArgumentException("JDBC URL must not be blank");
        }
        String trimmed = jdbcUrl.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                throw new IllegalArgumentException("JDBC URL contains invalid control character");
            }
        }
        String lower = trimmed.toLowerCase(Locale.ENGLISH);
        boolean allowedPrefix = false;
        int prefixLen = 0;
        for (String prefix : ALLOWED_JDBC_PREFIXES) {
            if (lower.startsWith(prefix)) {
                allowedPrefix = true;
                prefixLen = prefix.length();
                break;
            }
        }
        if (!allowedPrefix) {
            throw new IllegalArgumentException("Unsupported JDBC URL scheme; only MySQL, MariaDB and ClickHouse are allowed");
        }
        String rest = trimmed.substring(prefixLen);
        int q = rest.indexOf('?');
        String beforeQuery = q >= 0 ? rest.substring(0, q) : rest;
        String query = q >= 0 ? rest.substring(q + 1) : "";
        checkForbiddenParams(query);
        // Connector/J also parses parenthesized authority properties and semicolon-delimited attributes.
        int paren = beforeQuery.indexOf('(');
        if (paren >= 0) {
            checkForbiddenParams(beforeQuery.substring(paren));
        }
        int semi = beforeQuery.indexOf(';');
        if (semi >= 0) {
            checkForbiddenParams(beforeQuery.substring(semi + 1));
        }
    }

    private static void checkForbiddenParams(String segment)
    {
        if (segment == null || segment.isEmpty()) {
            return;
        }
        for (String token : segment.split("[&;,()]")) {
            if (token.isBlank()) {
                continue;
            }
            int eq = token.indexOf('=');
            String rawKey = (eq >= 0 ? token.substring(0, eq) : token).trim();
            if (rawKey.isEmpty()) {
                continue;
            }
            String decodedKey;
            try {
                decodedKey = URLDecoder.decode(rawKey, StandardCharsets.UTF_8).trim().toLowerCase(Locale.ENGLISH);
            }
            catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Malformed percent-encoding in JDBC URL parameter: " + rawKey, e);
            }
            if (FORBIDDEN_JDBC_PARAMS.contains(decodedKey)) {
                throw new IllegalArgumentException("Forbidden JDBC URL parameter: " + decodedKey);
            }
        }
    }

    private void validateUrl(String jdbcUrl)
    {
        if (allowTestH2 && jdbcUrl != null && jdbcUrl.trim().toLowerCase(Locale.ENGLISH).startsWith("jdbc:h2:mem:")) {
            String trimmed = jdbcUrl.trim();
            int semi = trimmed.indexOf(';');
            if (semi >= 0) {
                for (String token : trimmed.substring(semi + 1).split(";")) {
                    if (token.isBlank()) {
                        continue;
                    }
                    int eq = token.indexOf('=');
                    String key = (eq >= 0 ? token.substring(0, eq) : token).trim().toLowerCase(Locale.ENGLISH);
                    if (!ALLOWED_TEST_H2_PARAMS.contains(key)) {
                        throw new IllegalArgumentException("Forbidden H2 test parameter: " + key);
                    }
                }
            }
            return;
        }
        validateJdbcUrl(jdbcUrl);
    }

    /** Rolls back an open transaction and evicts the connection, so its session state dies with it. */
    private static void discard(Pool pool, Connection conn)
    {
        try {
            if (!conn.getAutoCommit()) {
                conn.rollback();
            }
        }
        catch (SQLException ignored) {
            // the connection is closed below either way, which also ends a transaction on the server
        }
        finally {
            pool.ds.evictConnection(conn);
        }
    }

    private static boolean restoreDatabase(Connection conn, Dialect dialect, String previous)
    {
        if (previous == null) {
            return false;
        }
        try {
            dialect.useDatabase(conn, previous);
            return true;
        }
        catch (SQLException e) {
            return false;
        }
    }

    private Pool acquirePool(ConnectionCache.ConnectionSpec spec)
    {
        while (true) {
            Pool pool = pools.get(spec.cid());
            if (pool == null || !pool.serves(spec)) {
                pool = rotate(spec);
            }
            if (pool.tryAcquire()) {
                return pool;
            }
        }
    }

    private Pool rotate(ConnectionCache.ConnectionSpec spec)
    {
        validateUrl(spec.jdbcUrl());
        Object lock = cidLocks.computeIfAbsent(spec.cid(), ignored -> new Object());
        synchronized (lock) {
            Pool current = pools.get(spec.cid());
            if (current != null && current.serves(spec)) {
                return current;
            }
            HikariConfig hc = hikariConfig(spec);
            Pool fresh = new Pool(spec, new HikariDataSource(hc));
            pools.put(spec.cid(), fresh);
            if (current != null) {
                log.info("JDBC pool of cid={} moves from v{} to v{}; the old pool closes when its queries finish",
                        spec.cid(), current.secretVersion, spec.secretVersion());
                current.retire();
            }
            return fresh;
        }
    }

    // visible for tests
    HikariConfig hikariConfig(ConnectionCache.ConnectionSpec spec)
    {
        validateUrl(spec.jdbcUrl());
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl(spec.jdbcUrl());
        hc.setUsername(spec.username());
        hc.setPassword(spec.password());
        hc.setMaximumPoolSize(maxPoolSize);
        hc.setMinimumIdle(1);
        hc.setConnectionTimeout(5_000);
        hc.setPoolName("uqp-cid-" + spec.cid() + "-v" + spec.secretVersion());
        if (Dialect.of(spec.jdbcUrl()) == Dialect.MYSQL) {
            hc.addDataSourceProperty("allowLoadLocalInfile", "false");
            hc.addDataSourceProperty("allowUrlInLocalInfile", "false");
            hc.addDataSourceProperty("autoDeserialize", "false");
            hc.addDataSourceProperty("allowMultiQueries", "false");
            hc.addDataSourceProperty("detectCustomCollations", "false");
            hc.addDataSourceProperty("connectTimeout", "5000");
            hc.addDataSourceProperty("socketTimeout", "300000");
        }
        return hc;
    }

    /** Retires and removes the pool of a revoked datasource; active queries finish before it closes. */
    void evict(String cid)
    {
        if (cid == null || cid.isBlank()) {
            return;
        }
        Object lock = cidLocks.computeIfAbsent(cid, ignored -> new Object());
        synchronized (lock) {
            Pool removed = pools.remove(cid);
            if (removed != null) {
                log.info("Evicting JDBC pool for revoked cid={} (v{})", cid, removed.secretVersion);
                removed.retire();
            }
            cidLocks.remove(cid, lock);
        }
    }

    // visible for tests
    HikariDataSource currentPool(String cid)
    {
        Pool pool = pools.get(cid);
        return pool == null ? null : pool.ds;
    }

    private static void cancelQuietly(Statement st)
    {
        try {
            st.cancel();
        }
        catch (Exception ignored) {
            // best effort
        }
    }

    private static int precision(ResultSetMetaData md, int i)
    {
        try {
            return md.getPrecision(i);
        }
        catch (Exception e) {
            return 0;
        }
    }

    private static int scale(ResultSetMetaData md, int i)
    {
        try {
            return md.getScale(i);
        }
        catch (Exception e) {
            return 0;
        }
    }

    private static boolean signed(ResultSetMetaData md, int i)
    {
        try {
            return md.isSigned(i);
        }
        catch (Exception e) {
            return true;
        }
    }

    private static long elapsedMs(long startNs)
    {
        return Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L);
    }

    private static String messageOf(Throwable t)
    {
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }

    @Override
    public void close()
    {
        pools.values().forEach(p -> p.ds.close());
        pools.clear();
        cidLocks.clear();
    }

    /** A pool and the number of queries using it; a retired pool closes when the last one ends. */
    private static final class Pool
    {
        final int secretVersion;
        final HikariDataSource ds;
        private final ConnectionCache.ConnectionSpec spec;
        private int users;
        private boolean retired;

        Pool(ConnectionCache.ConnectionSpec spec, HikariDataSource ds)
        {
            this.secretVersion = spec.secretVersion();
            this.spec = spec;
            this.ds = ds;
        }

        /** Same database and credentials, so a console change that keeps the version still gets a new pool. */
        boolean serves(ConnectionCache.ConnectionSpec other)
        {
            return secretVersion == other.secretVersion()
                    && Objects.equals(spec.jdbcUrl(), other.jdbcUrl())
                    && Objects.equals(spec.username(), other.username())
                    && Objects.equals(spec.password(), other.password());
        }

        synchronized boolean tryAcquire()
        {
            if (retired) {
                return false;
            }
            users++;
            return true;
        }

        synchronized void release()
        {
            users--;
            closeIfUnused();
        }

        synchronized void retire()
        {
            retired = true;
            closeIfUnused();
        }

        private void closeIfUnused()
        {
            if (retired && users == 0 && !ds.isClosed()) {
                ds.close();
            }
        }
    }
}
