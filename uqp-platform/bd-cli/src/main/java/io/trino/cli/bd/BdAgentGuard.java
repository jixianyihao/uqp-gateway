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

import java.io.IOException;
import java.io.StringWriter;
import java.io.Writer;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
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
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern GATEWAY_REASON = Pattern.compile("^\\[([A-Z][A-Z0-9_]*)] ");

    private final BdSettings settings;
    private final StatementClient client;
    private final String sql;
    private final URI server;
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
    private String spillProblem;
    private boolean completed;

    BdAgentGuard(BdSettings settings, StatementClient client, String sql, URI server, Optional<String> catalog, Optional<String> schema)
    {
        this.settings = settings;
        this.client = client;
        this.sql = sql;
        this.server = server;
        this.catalog = catalog;
        this.schema = schema;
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
            full = sameFormat.apply(fullWriter);
        }
        else if (settings.agent() && settings.limited()) {
            try {
                Path directory = BdFiles.directory(BdEnv.home().resolve("tmp"));
                BdFiles.deleteOlderThan(directory, "*.jsonl", SPILL_RETENTION);
                fullResultFile = directory.resolve(fileName(queryId()) + ".jsonl");
                fullWriter = BdFiles.newWriter(fullResultFile);
                full = new JsonPrinter(names, fullWriter);
                spill = true;
            }
            catch (IOException | RuntimeException e) {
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
        Optional<String> cid = BdCatalogClient.cidOf(server, catalog);
        Optional<String> engine = cid.flatMap(value -> BdCatalogClient.engineOf(server, value));
        String warning = warning();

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
        if (fullResultFile != null) {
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
            catch (IOException | RuntimeException e) {
                if (!spill) {
                    throw e;
                }
                abandonSpill(e);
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
            if (full == null) {
                return;
            }
            try {
                full.finish();
                fullWriter.close();
            }
            catch (IOException | RuntimeException e) {
                if (!spill) {
                    throw e;
                }
                abandonSpill(e);
                return;
            }
            if (spill && !truncated) {
                // nothing was cut: the agent already has every row on stdout
                deleteQuietly(fullResultFile);
                fullResultFile = null;
            }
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
