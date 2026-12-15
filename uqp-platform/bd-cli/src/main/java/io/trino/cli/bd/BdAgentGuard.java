package io.trino.cli.bd;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.trino.cli.ClientOptions.OutputFormat;
import io.trino.cli.CsvPrinter;
import io.trino.cli.JsonPrinter;
import io.trino.cli.OutputPrinter;
import io.trino.cli.TsvPrinter;
import io.trino.client.Column;
import io.trino.client.QueryError;
import io.trino.client.QueryStatusInfo;
import io.trino.client.StatementClient;
import io.trino.client.uri.TrinoUri;

import java.io.IOException;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static io.trino.cli.CsvPrinter.CsvOutputFormat.NO_HEADER;
import static io.trino.cli.CsvPrinter.CsvOutputFormat.NO_HEADER_AND_QUOTES;

/**
 * One statement's output guard (LLD 10.1): caps rows, cell characters and stdout bytes. When a cap is hit
 * the full result keeps streaming into --output-file, or in agent mode into ~/.bd-cli/tmp/<queryId>.jsonl
 * (0600); with neither, the query is cancelled at once (DELETE nextUri), which also frees the gateway's
 * concurrency slot. Afterwards it prints the agent summary line and records the local history.
 */
public final class BdAgentGuard
{
    static final String CELL_TRUNCATED = "...[truncated]";
    static final Duration SPILL_RETENTION = Duration.ofHours(24);
    static final long DEFAULT_MAX_SPILL_BYTES = 16L * 1024 * 1024;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern GATEWAY_REASON = Pattern.compile("^\\[([A-Z][A-Z0-9_]*)] ");

    private final BdSettings settings;
    private final StatementClient client;
    private final String sql;
    private final TrinoUri server;
    private final Optional<String> catalog;
    private final Optional<String> schema;
    private final long startedAtMillis = System.currentTimeMillis();
    private final long startNanos = System.nanoTime();

    private boolean wrapped;
    private long rows;
    private long printedRows;
    private boolean truncated;
    private boolean cancelledAtLimit;
    private boolean readToEnd;
    private Path fullResultFile;
    private boolean spill;
    private boolean spillCapped;
    private long spillCapBytes;
    private String spillProblem;
    private boolean completed;

    BdAgentGuard(BdSettings settings, StatementClient client, String sql, TrinoUri server, Optional<String> catalog, Optional<String> schema)
    {
        this.settings = settings;
        this.client = client;
        this.sql = sql;
        this.server = server;
        this.catalog = catalog;
        this.schema = schema;
    }

    static long maxSpillBytes()
    {
        Optional<String> configured = BdEnv.get(BdEnv.MAX_SPILL_BYTES);
        if (configured.isEmpty()) {
            return DEFAULT_MAX_SPILL_BYTES;
        }
        try {
            long value = Long.parseLong(configured.get());
            return value > 0 ? value : DEFAULT_MAX_SPILL_BYTES;
        }
        catch (NumberFormatException ignored) {
            return DEFAULT_MAX_SPILL_BYTES;
        }
    }

    /** Wraps the printer of a result set (Query.createOutputHandler). */
    public OutputPrinter wrap(OutputPrinter stdout, OutputFormat format, List<Column> columns, Function<Writer, OutputPrinter> sameFormat)
            throws IOException
    {
        wrapped = true;
        List<String> names = columns.stream().map(Column::getName).collect(Collectors.toList());
        OutputPrinter full = null;
        Writer fullWriter = null;
        if (settings.outputFile().isPresent()) {
            fullResultFile = settings.outputFile().get();
            try {
                fullWriter = settings.openOutputFile();
            }
            catch (IOException e) {
                throw new IOException("无法写入 --output-file " + fullResultFile + "：" + e.getMessage(), e);
            }
            try {
                full = sameFormat.apply(fullWriter);
            }
            catch (RuntimeException e) {
                closeQuietly(fullWriter);
                throw e;
            }
        }
        else if (settings.agent() && settings.limited()) {
            try {
                Path directory = BdFiles.directory(BdEnv.home().resolve("tmp"));
                BdFiles.deleteOlderThan(directory, "*.jsonl", SPILL_RETENTION);
                fullResultFile = directory.resolve(fileName(queryId()) + ".jsonl");
                spillCapBytes = maxSpillBytes();
                fullWriter = new CappedSpillWriter(BdFiles.newWriter(fullResultFile), spillCapBytes);
                full = new JsonPrinter(names, fullWriter);
                spill = true;
            }
            catch (IOException | RuntimeException e) {
                closeQuietly(fullWriter);
                fullWriter = null;
                deleteQuietly(fullResultFile);
                fullResultFile = null;
                spillProblem = e.toString();
            }
        }
        return new GuardedPrinter(stdout, format, names, full, fullWriter);
    }

    /** True when the guard cancelled the query because stdout was full and nothing saved the rest. */
    public boolean cancelledAtLimit()
    {
        return cancelledAtLimit;
    }

    /** Console.process: the statement ended (success, query failure or user abort). */
    public boolean finished(boolean success)
    {
        QueryStatusInfo status = status();
        QueryError error = status == null ? null : status.getError();
        readToEnd = success && error == null && !cancelledAtLimit;
        if (spillProblem != null && truncated && (readToEnd || cancelledAtLimit)) {
            complete(BdHistoryStore.FAILED, status, "RESULT_SPILL_FAILED", "无法保存完整查询结果：" + spillProblem);
            return false;
        }
        if (cancelledAtLimit || readToEnd) {
            complete(BdHistoryStore.SUCCEEDED, status, null, null);
            return true;
        }
        if (client != null && client.isClientAborted()) {
            complete(BdHistoryStore.CANCELED, status, "USER_CANCELED", "查询被用户取消");
        }
        else if (error != null) {
            complete(BdHistoryStore.FAILED, status, gatewayReason(error.getMessage()).orElse(error.getErrorName()), error.getMessage());
        }
        else {
            complete(BdHistoryStore.FAILED, status, "CLIENT_ERROR", "查询没有正常结束");
        }
        return false;
    }

    /** Console.process: the statement threw (submission rejected, transport error, unwritable output file). */
    public void failed(RuntimeException exception)
    {
        complete(BdHistoryStore.FAILED, status(), BdCli.errorCode(exception), BdCli.describe(exception, settings.debug()));
    }

    private QueryStatusInfo status()
    {
        if (client == null) {
            return null;
        }
        try {
            return client.isRunning() ? client.currentStatusInfo() : client.finalStatusInfo();
        }
        catch (RuntimeException noStatus) {
            return null;
        }
    }

    private String queryId()
    {
        QueryStatusInfo status = status();
        return status == null ? null : status.getId();
    }

    private void complete(String state, QueryStatusInfo status, String errorCode, String errorMessage)
    {
        if (completed) {
            return;
        }
        completed = true;
        String queryId = status == null ? null : status.getId();
        long elapsedMs = status != null && status.getStats() != null && status.getStats().getElapsedTimeMillis() > 0
                ? status.getStats().getElapsedTimeMillis()
                : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        Long rowCount = wrapped ? Long.valueOf(rows)
                : (status != null && status.getUpdateCount().isPresent() ? Long.valueOf(status.getUpdateCount().getAsLong()) : null);
        if (settings.agent() && !readToEnd) {
            rowCount = null;
        }
        if (settings.agent() && !BdHistoryStore.SUCCEEDED.equals(state)) {
            if (spill) {
                deleteQuietly(fullResultFile);
            }
            fullResultFile = null;
        }
        Optional<String> cid;
        Optional<String> engine;
        String warning = warning();
        if (settings.agent() && BdHistoryStore.SUCCEEDED.equals(state) && catalog.isPresent() && !catalog.get().isBlank()) {
            Optional<BdCatalogClient.Entry> metadata = BdCatalogClient.resolve(server, catalog.get());
            cid = metadata.map(entry -> entry.cid);
            engine = metadata.map(entry -> entry.engine);
            if (metadata.isEmpty()) {
                String unavailable = "查询已完成，未能确定当前目录对应的数据源和引擎。";
                warning = warning == null ? unavailable : warning + " " + unavailable;
            }
        }
        else {
            cid = BdCatalogClient.cidOf(server, catalog);
            engine = cid.flatMap(value -> BdCatalogClient.engineOf(server, value));
        }

        if (settings.agent()) {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("queryId", queryId);
            summary.put("cid", cid.orElse(null));
            summary.put("engine", engine.orElse(null));
            summary.put("elapsedMs", elapsedMs);
            summary.put("rowCount", rowCount);
            summary.put("truncated", truncated);
            summary.put("outputFile", fullResultFile == null ? null : fullResultFile.toAbsolutePath().toString());
            summary.put("warning", warning);
            if (!BdHistoryStore.SUCCEEDED.equals(state)) {
                Map<String, Object> error = new LinkedHashMap<>();
                error.put("code", errorCode);
                error.put("message", errorMessage);
                summary.put("error", error);
            }
            try {
                System.out.println(MAPPER.writeValueAsString(summary));
                System.out.flush();
            }
            catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }
        else if (warning != null) {
            System.err.println(warning);
        }
        else if (fullResultFile != null && wrapped) {
            System.err.println("完整结果（" + rows + " 行）已保存到 " + fullResultFile.toAbsolutePath());
        }

        if (settings.history() && sql != null && !sql.isBlank()) {
            BdHistoryStore.Entry entry = new BdHistoryStore.Entry();
            entry.executedAt = startedAtMillis / 1000;
            entry.queryId = queryId;
            entry.cid = cid.orElse(catalog.orElse(""));
            entry.catalog = catalog.orElse("");
            entry.schema = schema.orElse(null);
            entry.engine = engine.orElse(null);
            entry.sql = sql;
            entry.status = state;
            entry.errorCode = errorCode;
            entry.errorMessage = errorMessage;
            entry.elapsedMs = elapsedMs;
            entry.rowCount = rowCount;
            entry.truncated = truncated;
            entry.caller = settings.agent() ? "agent" : "human";
            entry.sessionId = settings.sessionId().orElse(null);
            BdCli.recordHistory(entry);
        }
    }

    /** Null unless the output was cut; for agents it says plainly not to conclude from partial rows. */
    private String warning()
    {
        if (!truncated) {
            return null;
        }
        StringBuilder text = new StringBuilder("结果已截断：");
        if (printedRows < rows || cancelledAtLimit) {
            text.append("只输出了前 ").append(printedRows).append(" 行");
        }
        else {
            text.append("部分单元格超过 ").append(settings.maxCellChars()).append(" 个字符，只输出了开头");
        }
        if (spillCapped) {
            text.append("；临时结果文件已达上限（").append(spillCapBytes).append(" 字节）");
            if (fullResultFile != null) {
                text.append("，仅保存了部分结果到 ").append(fullResultFile.toAbsolutePath());
            }
            text.append("，查询已取消，其余数据没有读取");
        }
        else if (fullResultFile != null) {
            text.append("；完整结果（").append(rows).append(" 行）在 ").append(fullResultFile.toAbsolutePath());
        }
        else if (cancelledAtLimit) {
            text.append("，查询已取消，其余数据没有读取");
            if (!settings.agent()) {
                text.append("。需要全部结果请加 --output-file <文件>，或调大 --max-rows / --max-output-bytes");
            }
        }
        if (spillProblem != null) {
            text.append("（完整结果没能保存：").append(spillProblem).append("）");
        }
        text.append(settings.agent() ? "。不要只根据输出的部分做汇总或下结论。" : "");
        return text.toString();
    }

    /** The gateway prefixes its own rejections with the reason, as in "[READ_ONLY_MODE] 只读模式下不能执行写语句". */
    static Optional<String> gatewayReason(String message)
    {
        Matcher matcher = GATEWAY_REASON.matcher(message == null ? "" : message);
        return matcher.find() ? Optional.of(matcher.group(1)) : Optional.empty();
    }

    private static String fileName(String queryId)
    {
        String name = queryId == null || queryId.isBlank() ? "query-" + System.currentTimeMillis() : queryId;
        return name.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private final class GuardedPrinter
            implements OutputPrinter
    {
        private final OutputPrinter stdout;
        private final OutputFormat format;
        private final List<String> names;
        private OutputPrinter full;
        private Writer fullWriter;
        private long printedBytes;
        private boolean stdoutFull;

        GuardedPrinter(OutputPrinter stdout, OutputFormat format, List<String> names, OutputPrinter full, Writer fullWriter)
        {
            this.stdout = stdout;
            this.format = format;
            this.names = names;
            this.full = full;
            this.fullWriter = fullWriter;
        }

        @Override
        public void printRows(List<List<?>> batch, boolean complete)
                throws IOException
        {
            rows += batch.size();
            writeFull(batch, complete);
            if (stdoutFull) {
                cancelIfNothingSaves();
                return;
            }
            List<List<?>> shown = new ArrayList<>(batch.size());
            for (List<?> row : batch) {
                List<?> display = capCells(row);
                long size = settings.maxOutputBytes() > 0 ? measure(display) : 0;
                boolean rowsLeft = settings.maxRows() == 0 || printedRows < settings.maxRows();
                boolean bytesLeft = settings.maxOutputBytes() == 0 || printedBytes + size <= settings.maxOutputBytes();
                if (!rowsLeft || !bytesLeft) {
                    stdoutFull = true;
                    truncated = true;
                    break;
                }
                shown.add(display);
                printedRows++;
                printedBytes += size;
            }
            if (!shown.isEmpty() || (complete && !stdoutFull)) {
                stdout.printRows(shown, complete && !stdoutFull);
            }
            if (stdoutFull) {
                cancelIfNothingSaves();
            }
        }

        private void cancelIfNothingSaves()
        {
            if (full == null && !cancelledAtLimit && client != null) {
                cancelledAtLimit = true;
                // DELETE nextUri: the backend stops and the gateway releases the slot
                client.close();
            }
        }

        private void writeFull(List<List<?>> batch, boolean complete)
                throws IOException
        {
            if (full == null) {
                return;
            }
            try {
                full.printRows(batch, complete);
            }
            catch (SpillLimitExceededException e) {
                stopSpillAtCap();
            }
            catch (IOException | RuntimeException e) {
                if (!spill) {
                    throw e;
                }
                abandonSpill(e);
            }
        }

        private void stopSpillAtCap()
        {
            spillCapped = true;
            truncated = true;
            long keepBytes = (fullWriter instanceof CappedSpillWriter)
                    ? ((CappedSpillWriter) fullWriter).completeLineBytes()
                    : 0L;
            full = null;
            closeQuietly(fullWriter);
            fullWriter = null;
            if (fullResultFile != null) {
                if (keepBytes <= 0) {
                    deleteQuietly(fullResultFile);
                    fullResultFile = null;
                }
                else {
                    try (FileChannel channel = FileChannel.open(fullResultFile, StandardOpenOption.WRITE)) {
                        channel.truncate(keepBytes);
                    }
                    catch (IOException ignored) {
                        deleteQuietly(fullResultFile);
                        fullResultFile = null;
                    }
                }
            }
            if (!cancelledAtLimit) {
                cancelledAtLimit = true;
                if (client != null) {
                    // DELETE nextUri: the backend stops and the gateway releases the slot
                    client.close();
                }
            }
        }

        private void abandonSpill(Exception e)
        {
            spillProblem = e.toString();
            full = null;
            closeQuietly(fullWriter);
            fullWriter = null;
            deleteQuietly(fullResultFile);
            fullResultFile = null;
        }

        private List<?> capCells(List<?> row)
        {
            int max = settings.maxCellChars();
            if (max <= 0) {
                return row;
            }
            List<Object> capped = null;
            for (int i = 0; i < row.size(); i++) {
                Object value = row.get(i);
                if (value instanceof String && ((String) value).length() > max) {
                    if (capped == null) {
                        capped = new ArrayList<>(row);
                    }
                    String text = (String) value;
                    int end = Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max;
                    capped.set(i, text.substring(0, end) + CELL_TRUNCATED);
                }
            }
            if (capped == null) {
                return row;
            }
            truncated = true;
            return capped;
        }

        /** Bytes the row takes on stdout: exact for JSON, CSV and TSV, close for the table formats. */
        private long measure(List<?> row)
                throws IOException
        {
            StringWriter buffer = new StringWriter();
            OutputPrinter printer;
            switch (format) {
                case JSON:
                    printer = new JsonPrinter(names, buffer);
                    break;
                case CSV:
                case CSV_HEADER:
                    printer = new CsvPrinter(names, buffer, NO_HEADER);
                    break;
                case CSV_UNQUOTED:
                case CSV_HEADER_UNQUOTED:
                    printer = new CsvPrinter(names, buffer, NO_HEADER_AND_QUOTES);
                    break;
                default:
                    printer = new TsvPrinter(names, buffer, false);
            }
            printer.printRows(Collections.singletonList(row), false);
            printer.finish();
            return buffer.toString().getBytes(StandardCharsets.UTF_8).length;
        }

        @Override
        public void finish()
                throws IOException
        {
            try {
                stdout.finish();
            }
            finally {
                closeFull();
            }
        }

        private void closeFull()
                throws IOException
        {
            if (full == null && fullWriter == null) {
                return;
            }
            OutputPrinter printer = full;
            Writer writer = fullWriter;
            full = null;
            fullWriter = null;
            Throwable primary = null;
            try {
                if (printer != null) {
                    printer.finish();
                }
            }
            catch (IOException | RuntimeException e) {
                primary = e;
            }
            finally {
                if (writer != null) {
                    try {
                        writer.close();
                    }
                    catch (IOException | RuntimeException closeError) {
                        if (primary == null) {
                            primary = closeError;
                        }
                        else {
                            primary.addSuppressed(closeError);
                        }
                    }
                }
            }
            if (primary != null) {
                if (!spill) {
                    if (primary instanceof IOException) {
                        throw (IOException) primary;
                    }
                    throw (RuntimeException) primary;
                }
                abandonSpill(primary instanceof Exception ? (Exception) primary : new RuntimeException(primary));
                return;
            }
            if (spill && !truncated) {
                // nothing was cut: the agent already has every row on stdout
                deleteQuietly(fullResultFile);
                fullResultFile = null;
            }
        }
    }

    private static final class SpillLimitExceededException
            extends IOException
    {
        SpillLimitExceededException(long limitBytes)
        {
            super("spill file exceeded limit of " + limitBytes + " bytes");
        }
    }

    static final class CappedSpillWriter
            extends Writer
    {
        private final Writer delegate;
        private final long maxBytes;
        private long writtenBytes;
        private long completeLineBytes;
        private boolean exceeded;

        CappedSpillWriter(Writer delegate, long maxBytes)
        {
            this.delegate = delegate;
            this.maxBytes = maxBytes;
        }

        long completeLineBytes()
        {
            return completeLineBytes;
        }

        @Override
        public void write(char[] cbuf, int off, int len)
                throws IOException
        {
            if (exceeded) {
                throw new SpillLimitExceededException(maxBytes);
            }
            long bytes = utf8Length(cbuf, off, len);
            if (writtenBytes + bytes > maxBytes) {
                exceeded = true;
                throw new SpillLimitExceededException(maxBytes);
            }
            delegate.write(cbuf, off, len);
            writtenBytes += bytes;
            for (int i = off + len - 1; i >= off; i--) {
                if (cbuf[i] == '\n') {
                    completeLineBytes = writtenBytes - utf8Length(cbuf, i + 1, (off + len) - (i + 1));
                    break;
                }
            }
        }

        @Override
        public void flush()
                throws IOException
        {
            delegate.flush();
        }

        @Override
        public void close()
                throws IOException
        {
            delegate.close();
        }

        private static long utf8Length(char[] cbuf, int off, int len)
        {
            long bytes = 0;
            int end = off + len;
            for (int i = off; i < end; i++) {
                char c = cbuf[i];
                if (c <= 0x7F) {
                    bytes += 1;
                }
                else if (c <= 0x7FF) {
                    bytes += 2;
                }
                else if (Character.isHighSurrogate(c) && i + 1 < end && Character.isLowSurrogate(cbuf[i + 1])) {
                    bytes += 4;
                    i++;
                }
                else {
                    bytes += 3;
                }
            }
            return bytes;
        }
    }

    private static void closeQuietly(Writer writer)
    {
        if (writer != null) {
            try {
                writer.close();
            }
            catch (IOException ignored) {
                // abandoned anyway
            }
        }
    }

    private static void deleteQuietly(Path file)
    {
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            }
            catch (IOException ignored) {
                // removed by the 24 h cleanup later
            }
        }
    }
}
