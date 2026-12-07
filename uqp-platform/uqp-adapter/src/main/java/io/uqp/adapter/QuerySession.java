package io.uqp.adapter;

import io.uqp.adapter.QueryEngineDriver.ColumnDef;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * One adapter query. The engine driver fills a bounded row buffer (it blocks while the client is
 * behind) and the client drains it page by page. Paging follows Trino: each page has a token, the
 * last page can be fetched again, older tokens are gone and the cursor advances only by the rows
 * actually returned.
 */
final class QuerySession
{
    enum State
    {
        RUNNING, FINISHED, FAILED
    }

    enum PageStatus
    {
        OK, GONE, NOT_FOUND
    }

    record QueryInfo(
            String cid,
            String user,
            String tenant,
            String resourceGroup,
            String workload,
            String engine,
            String sparkPool,
            String catalog,
            String schema,
            String sql) {}

    /** Result guards; a value of 0 or less disables the guard. */
    record Limits(long maxRows, long maxBytes, long maxRunTimeMs) {}

    record Page(long token, List<List<Object>> rows, boolean terminal, State state, String errorName, String errorMessage) {}

    record PageResult(PageStatus status, Page page) {}

    private record Row(List<Object> values, long bytes) {}

    final String queryId;
    final String slug;
    final QueryInfo info;
    final long createdAtMs;
    final long queuedMs;
    private final Limits limits;
    private final long pageMaxBytes;
    private final long bufferMaxBytes;
    private final Consumer<QuerySession> onTerminal;

    // guarded by this
    private final ArrayDeque<Row> buffer = new ArrayDeque<>();
    private long bufferBytes;
    private long lastPageBytes;
    // Shared by the instance until this session leaves its lookup map.
    private AtomicLong instanceCachedBytes;
    private long rowCount;
    private long totalBytes;
    private String backendQueryId;
    private String jdbcTraceId;
    private QueryEngineDriver.SparkScanMetrics sparkScanMetrics;
    private State state = State.RUNNING;
    private String errorName;
    private String errorMessage;
    private long endTimeMs;
    private Page lastPage;
    private long lastToken = -1;
    private boolean lastPageTerminal;
    private long closedAtMs;

    private volatile List<ColumnDef> columns = List.of();
    private volatile long lastAccessedMs;
    private volatile boolean driverRunning = true;
    private volatile boolean removeAfterDriver;
    private volatile long cpuTimeMs;
    private volatile long cancelSentAtMs;
    private volatile int cancelsSent;

    QuerySession(
            String queryId,
            String slug,
            QueryInfo info,
            Limits limits,
            long createdAtMs,
            long queuedMs,
            long pageMaxBytes,
            long bufferMaxBytes,
            AtomicLong instanceCachedBytes,
            Consumer<QuerySession> onTerminal)
    {
        this.queryId = queryId;
        this.slug = slug;
        this.info = info;
        this.limits = limits;
        this.createdAtMs = createdAtMs;
        this.queuedMs = queuedMs;
        this.pageMaxBytes = pageMaxBytes;
        // the producer must be able to fill a whole page, or a waiting page request never wakes up
        this.bufferMaxBytes = Math.max(bufferMaxBytes, pageMaxBytes);
        this.instanceCachedBytes = instanceCachedBytes;
        this.onTerminal = onTerminal;
        this.lastAccessedMs = System.currentTimeMillis();
    }

    /** Constant-time check of the random nextUri slug. */
    boolean slugMatches(String candidate)
    {
        return candidate != null && MessageDigest.isEqual(
                slug.getBytes(StandardCharsets.UTF_8),
                candidate.getBytes(StandardCharsets.UTF_8));
    }

    void setColumns(List<ColumnDef> columns)
    {
        this.columns = List.copyOf(columns);
    }

    List<ColumnDef> columns()
    {
        return columns;
    }

    /**
     * Adds one encoded row; waits while the buffer is full. Returns false when the query is no
     * longer running or a result guard tripped (the query then fails with EXCEEDED_RESULT_LIMIT).
     */
    boolean offer(List<Object> row)
            throws InterruptedException
    {
        // plus the comma that separates rows in a page's data array
        long bytes = TrinoType.jsonBytes(row) + 1;
        String guardMessage;
        synchronized (this) {
            while (state == State.RUNNING && bufferBytes >= bufferMaxBytes) {
                wait();
            }
            if (state != State.RUNNING) {
                return false;
            }
            if (limits.maxRows() > 0 && rowCount + 1 > limits.maxRows()) {
                guardMessage = "查询结果超过 " + limits.maxRows() + " 行的上限，请加 LIMIT 缩小结果";
            }
            else if (limits.maxBytes() > 0 && totalBytes + bytes > limits.maxBytes()) {
                guardMessage = "查询结果超过 " + limits.maxBytes() + " 字节的上限，请加 LIMIT 缩小结果";
            }
            else {
                buffer.addLast(new Row(row, bytes));
                bufferBytes += bytes;
                adjustCachedBytes(bytes);
                rowCount++;
                totalBytes += bytes;
                notifyAll();
                return true;
            }
        }
        if (fail("EXCEEDED_RESULT_LIMIT", guardMessage)) {
            cancelSent(System.currentTimeMillis());
        }
        return false;
    }

    /** Engine finished successfully. Rows still in the buffer stay readable. */
    synchronized boolean complete(long cpuMs)
    {
        return complete(cpuMs, null);
    }

    synchronized boolean complete(long cpuMs, QueryEngineDriver.SparkScanMetrics metrics)
    {
        if (state != State.RUNNING) {
            return false;
        }
        state = State.FINISHED;
        sparkScanMetrics = metrics;
        cpuTimeMs = cpuMs;
        endTimeMs = System.currentTimeMillis();
        notifyAll();
        // Capture the engine outcome before a client cancel can change an unread final page.
        onTerminal.accept(this);
        return true;
    }

    synchronized QueryEngineDriver.SparkScanMetrics sparkScanMetrics()
    {
        return sparkScanMetrics;
    }

    synchronized void setBackendQueryId(String id)
    {
        if (state == State.RUNNING && backendQueryId == null && id != null && !id.isBlank()) {
            backendQueryId = id;
        }
    }

    synchronized String backendQueryId()
    {
        return backendQueryId;
    }

    synchronized void setJdbcTraceId(String id)
    {
        if (state == State.RUNNING && jdbcTraceId == null && id != null && !id.isBlank()) {
            jdbcTraceId = id;
        }
    }

    synchronized String jdbcTraceId()
    {
        return jdbcTraceId;
    }

    /** Fails a running query (engine error, limit, run time). Returns true if this call ended it. */
    synchronized boolean fail(String name, String message)
    {
        if (state != State.RUNNING) {
            return false;
        }
        endTimeMs = System.currentTimeMillis();
        setFailed(name, message);
        onTerminal.accept(this);
        return true;
    }

    /**
     * Stops the query on the shell's initiative (cancel, abandoned, shutdown). A running query fails
     * and true is returned, so the caller cancels the engine work. A finished query whose rows the
     * client has not read yet fails for the client only.
     */
    boolean terminate(String name, String message)
    {
        synchronized (this) {
            if (state == State.FINISHED && closedAtMs == 0) {
                setFailed(name, message);
                return false;
            }
        }
        return fail(name, message);
    }

    private void setFailed(String name, String message)
    {
        state = State.FAILED;
        errorName = name;
        errorMessage = message;
        clearBuffer();
        notifyAll();
    }

    /**
     * Returns the page for a token. The next token gets new rows (waiting up to waitMs for a full
     * page or the end of the query); the current token gets the same page again; older tokens are gone.
     */
    synchronized PageResult page(long token, long waitMs)
            throws InterruptedException
    {
        lastAccessedMs = System.currentTimeMillis();
        long deadline = lastAccessedMs + Math.max(0, waitMs);
        while (true) {
            if (lastPage != null && token == lastPage.token()) {
                return new PageResult(PageStatus.OK, lastPage);
            }
            if (lastToken >= 0 && token <= lastToken) {
                return new PageResult(PageStatus.GONE, null);
            }
            long expected = lastToken < 0 ? 0 : (lastPageTerminal ? -1 : lastToken + 1);
            if (token != expected) {
                return new PageResult(PageStatus.NOT_FOUND, null);
            }
            if (state != State.RUNNING || bufferBytes >= pageMaxBytes) {
                break;
            }
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) {
                break;
            }
            wait(left);
        }

        List<List<Object>> rows = new ArrayList<>();
        long bytes = 0;
        while (!buffer.isEmpty()) {
            Row next = buffer.peekFirst();
            if (!rows.isEmpty() && bytes + next.bytes() > pageMaxBytes) {
                break;
            }
            buffer.pollFirst();
            rows.add(next.values());
            bytes += next.bytes();
            bufferBytes -= next.bytes();
        }
        if (!rows.isEmpty()) {
            notifyAll();
        }
        boolean terminal = state == State.FAILED || (state == State.FINISHED && buffer.isEmpty());
        // The new page's rows were already counted on offer. Only the previous retry page expires.
        adjustCachedBytes(-lastPageBytes);
        lastPageBytes = bytes;
        lastToken = token;
        lastPageTerminal = terminal;
        lastPage = new Page(token, rows, terminal, terminal ? state : State.RUNNING, errorName, errorMessage);
        lastAccessedMs = System.currentTimeMillis();
        if (terminal && closedAtMs == 0) {
            closedAtMs = lastAccessedMs;
        }
        return new PageResult(PageStatus.OK, lastPage);
    }

    /** Client heartbeat. */
    void touch()
    {
        lastAccessedMs = System.currentTimeMillis();
    }

    /** The client is done with the query: free the buffer and cached retry page, and start the retention clock. */
    synchronized void close(long nowMs)
    {
        if (closedAtMs == 0) {
            closedAtMs = nowMs;
        }
        clearBuffer();
        clearLastPage();
        notifyAll();
    }

    /** Releases the cached retry page from an already-closed or terminal session to relieve cache pressure. */
    synchronized long evictLastPageIfClosed()
    {
        if (closedAtMs == 0 && (lastPage == null || !lastPage.terminal())) {
            return 0;
        }
        long freed = lastPageBytes;
        if (freed > 0 || lastPage != null) {
            clearLastPage();
        }
        return freed;
    }

    private void clearBuffer()
    {
        adjustCachedBytes(-bufferBytes);
        buffer.clear();
        bufferBytes = 0;
    }

    private void clearLastPage()
    {
        adjustCachedBytes(-lastPageBytes);
        lastPageBytes = 0;
        lastPage = null;
    }

    /** A request that already holds this session may still finish after removal. */
    synchronized void detachFromCache()
    {
        adjustCachedBytes(-bufferBytes - lastPageBytes);
        instanceCachedBytes = null;
    }

    private void adjustCachedBytes(long delta)
    {
        if (instanceCachedBytes != null && delta != 0) {
            instanceCachedBytes.addAndGet(delta);
        }
    }

    void driverFinished()
    {
        driverRunning = false;
    }

    /** Records that the shell asked the engine to stop this query. */
    synchronized void cancelSent(long nowMs)
    {
        cancelSentAtMs = nowMs;
        cancelsSent++;
    }

    long cancelSentAtMs()
    {
        return cancelSentAtMs;
    }

    int cancelsSent()
    {
        return cancelsSent;
    }

    boolean isDriverRunning()
    {
        return driverRunning;
    }

    void removeWhenDriverFinishes()
    {
        removeAfterDriver = true;
    }

    boolean shouldRemoveAfterDriver()
    {
        return removeAfterDriver;
    }

    /** Running, or finished with a final page the client has not fetched yet. */
    synchronized boolean needsDrainWait()
    {
        return closedAtMs == 0 && (state == State.RUNNING || state == State.FINISHED);
    }

    long deadlineMs()
    {
        return limits.maxRunTimeMs() > 0 ? createdAtMs + limits.maxRunTimeMs() : Long.MAX_VALUE;
    }

    long maxRunTimeMs()
    {
        return limits.maxRunTimeMs();
    }

    synchronized State state()
    {
        return state;
    }

    synchronized String errorName()
    {
        return errorName;
    }

    synchronized String errorMessage()
    {
        return errorMessage;
    }

    synchronized long rowCount()
    {
        return rowCount;
    }

    synchronized long totalBytes()
    {
        return totalBytes;
    }

    synchronized long bufferedBytes()
    {
        return bufferBytes;
    }

    synchronized long endTimeMs()
    {
        return endTimeMs;
    }

    synchronized long closedAtMs()
    {
        return closedAtMs;
    }

    long lastAccessedMs()
    {
        return lastAccessedMs;
    }

    long cpuTimeMs()
    {
        return cpuTimeMs;
    }
}
