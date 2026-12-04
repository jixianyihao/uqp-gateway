package io.uqp.adapter;

import com.google.protobuf.ByteString;
import com.google.rpc.ErrorInfo;
import io.grpc.ChannelCredentials;
import io.grpc.Context;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.TlsChannelCredentials;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.DateMilliVector;
import org.apache.arrow.vector.DurationVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.TimeMicroVector;
import org.apache.arrow.vector.TimeMilliVector;
import org.apache.arrow.vector.TimeNanoVector;
import org.apache.arrow.vector.TimeSecVector;
import org.apache.arrow.vector.TimeStampVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.MapVector;
import org.apache.arrow.vector.complex.impl.UnionMapReader;
import org.apache.arrow.vector.ipc.ArrowStreamReader;
import org.apache.arrow.vector.types.TimeUnit;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.util.Text;
import org.apache.spark.connect.proto.Catalog;
import org.apache.spark.connect.proto.DataType;
import org.apache.spark.connect.proto.ExecutePlanRequest;
import org.apache.spark.connect.proto.ExecutePlanResponse;
import org.apache.spark.connect.proto.Expression;
import org.apache.spark.connect.proto.InterruptRequest;
import org.apache.spark.connect.proto.Plan;
import org.apache.spark.connect.proto.Relation;
import org.apache.spark.connect.proto.ReleaseSessionRequest;
import org.apache.spark.connect.proto.ReleaseSessionResponse;
import org.apache.spark.connect.proto.SQL;
import org.apache.spark.connect.proto.SetCurrentDatabase;
import org.apache.spark.connect.proto.SparkConnectServiceGrpc;
import org.apache.spark.connect.proto.UserContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import static java.util.concurrent.TimeUnit.SECONDS;

/**
 * Spark engine driver for {@code spark-adapter}: Spark Connect (gRPC) to the pool's Spark Connect server, with the
 * shared token as a bearer token (LLD §5.4). Each query runs in its own server session, released when the query
 * ends, so session state never leaks from one query to the next. Results arrive as Arrow batches and reach the
 * shell row by row; while the client is behind, the driver stops reading and gRPC flow control holds the server.
 */
public final class SparkConnectDriver
        implements QueryEngineDriver
{
    private static final Logger log = LoggerFactory.getLogger(SparkConnectDriver.class);
    static final int DEFAULT_PORT = 15002;
    /** Spark sends Arrow batches of about 4 MiB (spark.connect.grpc.arrow.maxBatchSize); one wide row may need more. */
    static final int MAX_MESSAGE_BYTES = 32 << 20;
    private static final String CLIENT_TYPE = "uqp-adapter";
    private static final Metadata.Key<String> AUTHORIZATION = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    private static final long CONTROL_DEADLINE_SEC = 10;
    /** LLD §5.4: session statements are not supported. */
    private static final Set<String> SESSION_KEYWORDS = Set.of(
            "SET", "RESET", "USE", "BEGIN", "START", "COMMIT", "ROLLBACK", "ADD", "CACHE", "UNCACHE", "CLEAR", "DECLARE");

    /** Where the Spark Connect server listens, from {@code sc://host:port[/;use_ssl=true]}. */
    record Target(String host, int port, boolean tls)
    {
        static Target parse(String url)
        {
            if (url == null || !url.startsWith("sc://")) {
                throw new IllegalArgumentException("Spark Connect URL must look like sc://host:port, got " + url);
            }
            String rest = url.substring("sc://".length());
            int params = rest.indexOf('/');
            String authority = params < 0 ? rest : rest.substring(0, params);
            URI uri = URI.create("sc://" + authority);
            if (uri.getHost() == null) {
                throw new IllegalArgumentException("Spark Connect URL has no host: " + url);
            }
            boolean tls = params >= 0 && rest.substring(params).toLowerCase(Locale.ENGLISH).contains(";use_ssl=true");
            return new Target(uri.getHost(), uri.getPort() > 0 ? uri.getPort() : DEFAULT_PORT, tls);
        }
    }

    /** One running query: its server session and operation, and the context that cancels its calls. */
    private record Running(String sessionId, String operationId, UserContext user, Metadata headers, Context.CancellableContext context) {}

    private final ManagedChannel channel;
    private final Supplier<String> token;
    private final BufferAllocator allocator;
    private final Map<String, Running> running = new ConcurrentHashMap<>();

    /**
     * @param token read for every query (the mounted secret file), so a rotated token is picked up
     * @param arrowMemoryBytes off-heap memory for decoding result batches of all running queries
     */
    public SparkConnectDriver(String url, Supplier<String> token, long arrowMemoryBytes)
    {
        this(url, token, arrowMemoryBytes, null);
    }

    SparkConnectDriver(String url, Supplier<String> token, long arrowMemoryBytes, Path caFile)
    {
        this(channel(Target.parse(url), caFile), token, arrowMemoryBytes);
    }

    SparkConnectDriver(ManagedChannel channel, Supplier<String> token, long arrowMemoryBytes)
    {
        this.channel = channel;
        this.token = token;
        this.allocator = new RootAllocator(arrowMemoryBytes);
    }

    private static ManagedChannel channel(Target target, Path caFile)
    {
        ChannelCredentials credentials = target.tls() ? TlsChannelCredentials.create() : InsecureChannelCredentials.create();
        if (target.tls() && caFile != null) {
            try {
                credentials = TlsChannelCredentials.newBuilder().trustManager(caFile.toFile()).build();
            }
            catch (IOException e) {
                throw new UncheckedIOException("Cannot read Spark Connect CA bundle " + caFile, e);
            }
        }
        return Grpc.newChannelBuilderForAddress(target.host(), target.port(), credentials)
                .maxInboundMessageSize(MAX_MESSAGE_BYTES)
                .userAgent(CLIENT_TYPE)
                .build();
    }

    @Override
    public String kind()
    {
        return "SPARK";
    }

    @Override
    public void execute(ExecutionRequest req, ConnectionCache.ConnectionSpec conn, ResultSink sink)
    {
        long startNs = System.nanoTime();
        if (isSessionStatement(req.sql())) {
            sink.onFailed("SESSION_STATEMENT", "Spark 查询不支持 SET、USE、事务、临时表、ADD、CACHE 这类会话语句；请用库名.表名指定表");
            return;
        }
        List<Expression> args;
        try {
            args = parameters(req.params());
        }
        catch (IllegalArgumentException e) {
            sink.onFailed("INVALID_PARAMS", e.getMessage());
            return;
        }
        Metadata headers = new Metadata();
        try {
            String secret = token.get();
            if (secret != null && !secret.isBlank()) {
                headers.put(AUTHORIZATION, "Bearer " + secret.trim());
            }
        }
        catch (RuntimeException e) {
            sink.onFailed("SPARK_UNAVAILABLE", "读不到 Spark 执行服务的连接凭证：" + messageOf(e));
            return;
        }
        String account = req.user() == null || req.user().isBlank() ? "unknown" : req.user();
        Running run = new Running(
                UUID.randomUUID().toString(),
                UUID.randomUUID().toString(),
                UserContext.newBuilder().setUserId(account).setUserName(account).build(),
                headers,
                Context.current().withCancellation());
        running.put(req.queryId(), run);
        try {
            // a cancel that arrived before the query was registered
            if (sink.isCancelled()) {
                return;
            }
            Context previous = run.context().attach();
            try {
                run(req, args, run, sink, startNs);
            }
            finally {
                run.context().detach(previous);
            }
        }
        catch (StatusRuntimeException e) {
            if (!sink.isCancelled()) {
                String name = errorName(e);
                if (name.equals("SPARK_UNAVAILABLE") || e.getStatus().getCode() == Status.Code.RESOURCE_EXHAUSTED) {
                    log.warn("Spark query {} failed: {}", req.queryId(), e.getStatus());
                }
                else {
                    // the user's SQL, not the service
                    log.info("Spark query {} failed: {} {}", req.queryId(), name, e.getStatus().getCode());
                }
                sink.onFailed(name, errorMessage(e));
            }
        }
        catch (IOException | RuntimeException e) {
            if (!sink.isCancelled()) {
                log.warn("Spark query {} failed", req.queryId(), e);
                sink.onFailed("SPARK_EXECUTION_ERROR", "读取 Spark 查询结果失败：" + messageOf(e));
            }
        }
        finally {
            running.remove(req.queryId(), run);
            run.context().cancel(null);
            // ends whatever still runs in the session (an interrupted or abandoned query) and frees it on the server
            release(run);
        }
    }

    private void run(ExecutionRequest req, List<Expression> args, Running run, ResultSink sink, long startNs)
            throws IOException
    {
        SparkConnectServiceGrpc.SparkConnectServiceBlockingStub stub = SparkConnectServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(run.headers()));
        if (req.schema() != null && !req.schema().isBlank()) {
            // LLD §5.4: unqualified table names resolve in the session schema (X-Trino-Schema)
            Relation use = Relation.newBuilder()
                    .setCatalog(Catalog.newBuilder().setSetCurrentDatabase(SetCurrentDatabase.newBuilder().setDbName(req.schema().trim())))
                    .build();
            Iterator<ExecutePlanResponse> done = stub.withDeadlineAfter(CONTROL_DEADLINE_SEC * 6, SECONDS)
                    .executePlan(request(run, use, null, null));
            done.forEachRemaining(r -> { });
        }
        Relation query = Relation.newBuilder().setSql(SQL.newBuilder().setQuery(req.sql()).addAllPosArguments(args)).build();
        long deadlineSec = req.maxRunTimeSec() > 0 ? req.maxRunTimeSec() + 60L : 4 * 3600L;
        Iterator<ExecutePlanResponse> responses = stub.withDeadlineAfter(deadlineSec, SECONDS)
                .executePlan(request(run, query, run.operationId(), req.queryId()));
        ArrowRows rows = new ArrowRows(sink, allocator);
        SparkExecutionMetrics metrics = new SparkExecutionMetrics();
        while (responses.hasNext()) {
            ExecutePlanResponse response = responses.next();
            metrics.observe(response);
            if (response.hasArrowBatch() && !rows.read(response.getArrowBatch().getData())) {
                // the shell refused a row (cancel or result limit): stop the engine work
                stop(run);
                return;
            }
        }
        rows.finish();
        sink.onCompleted(Math.max(1L, (System.nanoTime() - startNs) / 1_000_000L), metrics.result());
    }

    private static ExecutePlanRequest request(Running run, Relation root, String operationId, String queryId)
    {
        ExecutePlanRequest.Builder b = ExecutePlanRequest.newBuilder()
                .setSessionId(run.sessionId())
                .setUserContext(run.user())
                .setClientType(CLIENT_TYPE)
                .setPlan(Plan.newBuilder().setRoot(root));
        if (operationId != null) {
            b.setOperationId(operationId);
        }
        if (queryId != null) {
            // shows up on the Spark jobs, so operators can find the UQP query
            b.addTags("uqp-" + queryId);
        }
        return b.build();
    }

    @Override
    public void cancel(String queryId)
    {
        Running run = running.get(queryId);
        if (run != null) {
            stop(run);
        }
    }

    /** Interrupts the query's operation on the server, then cancels its call so the reading thread returns. */
    private void stop(Running run)
    {
        try {
            // outside the query's own context, which is cancelled right after
            Context.current().fork().call(() -> SparkConnectServiceGrpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(run.headers()))
                    .withDeadlineAfter(CONTROL_DEADLINE_SEC, SECONDS)
                    .interrupt(InterruptRequest.newBuilder()
                            .setSessionId(run.sessionId())
                            .setUserContext(run.user())
                            .setClientType(CLIENT_TYPE)
                            .setInterruptType(InterruptRequest.InterruptType.INTERRUPT_TYPE_OPERATION_ID)
                            .setOperationId(run.operationId())
                            .build()));
        }
        catch (Exception e) {
            log.debug("Spark interrupt of operation {} failed: {}", run.operationId(), e.toString());
        }
        run.context().cancel(null);
    }

    private void release(Running run)
    {
        Context.current().fork().run(() -> SparkConnectServiceGrpc.newStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(run.headers()))
                .withDeadlineAfter(CONTROL_DEADLINE_SEC, SECONDS)
                .releaseSession(
                        ReleaseSessionRequest.newBuilder().setSessionId(run.sessionId()).setUserContext(run.user()).setClientType(CLIENT_TYPE).build(),
                        new StreamObserver<>()
                        {
                            @Override
                            public void onNext(ReleaseSessionResponse value) {}

                            @Override
                            public void onError(Throwable t)
                            {
                                log.debug("Releasing Spark session {} failed: {}", run.sessionId(), t.toString());
                            }

                            @Override
                            public void onCompleted() {}
                        }));
    }

    @Override
    public void close()
    {
        channel.shutdown();
        try {
            if (!channel.awaitTermination(5, SECONDS)) {
                channel.shutdownNow();
            }
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            channel.shutdownNow();
        }
        try {
            allocator.close();
        }
        catch (RuntimeException e) {
            // a query still holding a batch at shutdown
            log.warn("Arrow memory not fully released at shutdown: {}", e.getMessage());
        }
    }

    /** First keyword SET/USE/BEGIN/..., or CREATE [OR REPLACE] [GLOBAL] TEMP|TEMPORARY. */
    static boolean isSessionStatement(String sql)
    {
        List<String> words = leadingWords(sql, 5);
        if (words.isEmpty()) {
            return false;
        }
        if (SESSION_KEYWORDS.contains(words.getFirst())) {
            return true;
        }
        if (words.getFirst().equals("CREATE")) {
            for (String w : words.subList(1, words.size())) {
                if (w.equals("TEMP") || w.equals("TEMPORARY")) {
                    return true;
                }
                if (!w.equals("OR") && !w.equals("REPLACE") && !w.equals("GLOBAL")) {
                    break;
                }
            }
        }
        return false;
    }

    /** Upper-cased leading words of a statement, skipping blanks, comments and opening parentheses. */
    private static List<String> leadingWords(String sql, int max)
    {
        List<String> words = new ArrayList<>();
        int i = 0;
        int n = sql == null ? 0 : sql.length();
        while (i < n && words.size() < max) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c) || c == '(') {
                i++;
            }
            else if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                int end = sql.indexOf('\n', i);
                i = end < 0 ? n : end + 1;
            }
            else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                // Spark allows nested bracketed comments
                int depth = 0;
                while (i < n) {
                    if (sql.startsWith("/*", i)) {
                        depth++;
                        i += 2;
                    }
                    else if (sql.startsWith("*/", i)) {
                        depth--;
                        i += 2;
                        if (depth == 0) {
                            break;
                        }
                    }
                    else {
                        i++;
                    }
                }
            }
            else if (Character.isLetter(c) || c == '_') {
                int start = i;
                while (i < n && (Character.isLetterOrDigit(sql.charAt(i)) || sql.charAt(i) == '_')) {
                    i++;
                }
                words.add(sql.substring(start, i).toUpperCase(Locale.ENGLISH));
            }
            else {
                break;
            }
        }
        return words;
    }

    /** Positional parameters (X-Uqp-Params) as Spark literals for the {@code ?} markers. */
    static List<Expression> parameters(List<Object> params)
    {
        if (params == null || params.isEmpty()) {
            return List.of();
        }
        List<Expression> out = new ArrayList<>(params.size());
        for (Object p : params) {
            Expression.Literal.Builder b = Expression.Literal.newBuilder();
            switch (p) {
                case null -> b.setNull(DataType.newBuilder().setNull(DataType.NULL.getDefaultInstance()));
                case Boolean v -> b.setBoolean(v);
                case Integer v -> b.setInteger(v);
                case Long v -> b.setLong(v);
                case Double v -> b.setDouble(v);
                case String v -> b.setString(v);
                case BigInteger v when v.bitLength() < 64 -> b.setLong(v.longValue());
                case BigInteger v -> b.setDecimal(decimal(new BigDecimal(v)));
                case BigDecimal v -> b.setDecimal(decimal(v));
                default -> throw new IllegalArgumentException("查询参数只能是数字、字符串、布尔值或 null");
            }
            out.add(Expression.newBuilder().setLiteral(b).build());
        }
        return out;
    }

    private static Expression.Literal.Decimal decimal(BigDecimal v)
    {
        BigDecimal d = v.scale() < 0 ? v.setScale(0) : v;
        int precision = Math.max(d.precision(), d.scale());
        if (precision > 38) {
            throw new IllegalArgumentException("查询参数 " + v + " 超过 38 位精度");
        }
        return Expression.Literal.Decimal.newBuilder().setValue(d.toPlainString()).setPrecision(precision).setScale(d.scale()).build();
    }

    /** Trino error names for the common Spark errors; anything else is SPARK_EXECUTION_ERROR. */
    static String errorName(StatusRuntimeException e)
    {
        Status.Code code = e.getStatus().getCode();
        if (code == Status.Code.UNAVAILABLE || code == Status.Code.UNAUTHENTICATED || code == Status.Code.PERMISSION_DENIED) {
            return "SPARK_UNAVAILABLE";
        }
        if (code == Status.Code.DEADLINE_EXCEEDED) {
            return "EXCEEDED_TIME_LIMIT";
        }
        String errorClass = errorClass(e);
        if (errorClass.startsWith("PARSE_SYNTAX_ERROR")) {
            return "SYNTAX_ERROR";
        }
        if (errorClass.startsWith("TABLE_OR_VIEW_NOT_FOUND")) {
            return "TABLE_NOT_FOUND";
        }
        if (errorClass.startsWith("SCHEMA_NOT_FOUND")) {
            return "SCHEMA_NOT_FOUND";
        }
        if (errorClass.startsWith("UNRESOLVED_COLUMN")) {
            return "COLUMN_NOT_FOUND";
        }
        return "SPARK_EXECUTION_ERROR";
    }

    static String errorMessage(StatusRuntimeException e)
    {
        Status status = e.getStatus();
        return switch (status.getCode()) {
            case UNAVAILABLE -> "连不上 Spark 执行服务，请稍后重试";
            case UNAUTHENTICATED, PERMISSION_DENIED -> "Spark 执行服务不认这个连接凭证，请联系平台管理员";
            case DEADLINE_EXCEEDED -> "Spark 查询超过最长运行时间，已取消";
            case RESOURCE_EXHAUSTED -> "Spark 返回的单批结果太大（超过 " + (MAX_MESSAGE_BYTES >> 20) + "MB），请减少列或缩小单行";
            default -> status.getDescription() != null && !status.getDescription().isBlank()
                    ? status.getDescription()
                    : "Spark 查询失败（" + status.getCode() + "）";
        };
    }

    /** Spark's error class (for example TABLE_OR_VIEW_NOT_FOUND) from the status details, or "". */
    private static String errorClass(StatusRuntimeException e)
    {
        com.google.rpc.Status status = StatusProto.fromThrowable(e);
        if (status != null) {
            for (com.google.protobuf.Any detail : status.getDetailsList()) {
                if (detail.is(ErrorInfo.class)) {
                    try {
                        String errorClass = detail.unpack(ErrorInfo.class).getMetadataOrDefault("errorClass", "");
                        if (!errorClass.isEmpty()) {
                            return errorClass;
                        }
                    }
                    catch (com.google.protobuf.InvalidProtocolBufferException ignored) {
                        // fall back to the message
                    }
                }
            }
        }
        // the message starts with [ERROR_CLASS] when the details are missing
        String description = e.getStatus().getDescription();
        if (description != null && description.startsWith("[")) {
            int end = description.indexOf(']');
            if (end > 1) {
                return description.substring(1, end);
            }
        }
        return "";
    }

    private static String messageOf(Throwable t)
    {
        return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
    }

    /** Decodes Arrow batches into rows of Trino-encoded values; the columns come from the first batch. */
    static final class ArrowRows
    {
        private final ResultSink sink;
        private final BufferAllocator allocator;
        private TrinoType[] types;

        ArrowRows(ResultSink sink, BufferAllocator allocator)
        {
            this.sink = sink;
            this.allocator = allocator;
        }

        /** Returns false as soon as the sink refuses a row. */
        boolean read(ByteString batch)
                throws IOException
        {
            try (ArrowStreamReader reader = new ArrowStreamReader(batch.newInput(), allocator)) {
                VectorSchemaRoot root = reader.getVectorSchemaRoot();
                if (types == null) {
                    List<ColumnDef> columns = new ArrayList<>();
                    for (Field f : root.getSchema().getFields()) {
                        columns.add(new ColumnDef(f.getName(), trinoType(f)));
                    }
                    types = columns.stream().map(ColumnDef::type).toArray(TrinoType[]::new);
                    sink.onColumns(columns);
                }
                while (reader.loadNextBatch()) {
                    List<FieldVector> vectors = root.getFieldVectors();
                    int count = root.getRowCount();
                    for (int r = 0; r < count; r++) {
                        List<Object> row = new ArrayList<>(types.length);
                        for (int c = 0; c < types.length; c++) {
                            row.add(types[c].encode(value(vectors.get(c), r)));
                        }
                        if (!sink.onRow(row)) {
                            return false;
                        }
                    }
                }
            }
            return true;
        }

        /** Spark always sends at least one batch; without one the result has no columns. */
        void finish()
        {
            if (types == null) {
                types = new TrinoType[0];
                sink.onColumns(List.of());
            }
        }
    }

    /** The Trino type a client sees for an Arrow column of a Spark result. */
    static TrinoType trinoType(Field field)
    {
        ArrowType type = field.getType();
        return switch (type) {
            case ArrowType.Int i -> switch (i.getBitWidth()) {
                case 8 -> i.getIsSigned() ? TrinoType.TINYINT : TrinoType.SMALLINT;
                case 16 -> i.getIsSigned() ? TrinoType.SMALLINT : TrinoType.INTEGER;
                case 32 -> i.getIsSigned() ? TrinoType.INTEGER : TrinoType.BIGINT;
                default -> i.getIsSigned() ? TrinoType.BIGINT : TrinoType.decimal(20, 0);
            };
            case ArrowType.FloatingPoint fp -> fp.getPrecision() == org.apache.arrow.vector.types.FloatingPointPrecision.DOUBLE
                    ? TrinoType.DOUBLE
                    : TrinoType.REAL;
            case ArrowType.Bool _ -> TrinoType.BOOLEAN;
            case ArrowType.Decimal d -> d.getPrecision() <= 38 ? TrinoType.decimal(d.getPrecision(), d.getScale()) : TrinoType.VARCHAR;
            case ArrowType.Binary _ -> TrinoType.VARBINARY;
            case ArrowType.LargeBinary _ -> TrinoType.VARBINARY;
            case ArrowType.FixedSizeBinary _ -> TrinoType.VARBINARY;
            case ArrowType.Date _ -> TrinoType.DATE;
            case ArrowType.Timestamp t -> t.getTimezone() == null
                    ? TrinoType.timestamp(fractionDigits(t.getUnit()))
                    : TrinoType.timestampWithTimeZone(fractionDigits(t.getUnit()));
            case ArrowType.Time t -> TrinoType.time(fractionDigits(t.getUnit()));
            // strings, intervals, arrays, maps, structs and the NULL type: text (nested values as JSON)
            default -> TrinoType.VARCHAR;
        };
    }

    private static int fractionDigits(TimeUnit unit)
    {
        return switch (unit) {
            case SECOND -> 0;
            case MILLISECOND -> 3;
            case MICROSECOND -> 6;
            case NANOSECOND -> 9;
        };
    }

    /** A Java value TrinoType can encode: java.time for dates and times, a Map for a Spark map, plain values otherwise. */
    static Object value(FieldVector v, int i)
    {
        if (v.isNull(i)) {
            return null;
        }
        if (v instanceof TimeStampVector ts && ts.getField().getType() instanceof ArrowType.Timestamp t && t.getTimezone() != null) {
            long raw = ts.get(i);
            Instant instant = switch (t.getUnit()) {
                case SECOND -> Instant.ofEpochSecond(raw);
                case MILLISECOND -> Instant.ofEpochMilli(raw);
                case MICROSECOND -> Instant.ofEpochSecond(Math.floorDiv(raw, 1_000_000L), Math.floorMod(raw, 1_000_000L) * 1_000L);
                case NANOSECOND -> Instant.ofEpochSecond(Math.floorDiv(raw, 1_000_000_000L), Math.floorMod(raw, 1_000_000_000L));
            };
            return instant.atZone(zone(t.getTimezone()));
        }
        return switch (v) {
            case DateDayVector d -> LocalDate.ofEpochDay(d.get(i));
            case DateMilliVector d -> LocalDateTime.ofEpochSecond(Math.floorDiv(d.get(i), 1000L), 0, ZoneOffset.UTC).toLocalDate();
            case TimeSecVector t -> LocalTime.ofSecondOfDay(t.get(i));
            case TimeMilliVector t -> LocalTime.ofNanoOfDay(t.get(i) * 1_000_000L);
            case TimeMicroVector t -> LocalTime.ofNanoOfDay(t.get(i) * 1_000L);
            case TimeNanoVector t -> LocalTime.ofNanoOfDay(t.get(i));
            case DurationVector d -> d.getObject(i).toString();
            case MapVector m -> mapValue(m, i);
            default -> {
                Object o = v.getObject(i);
                yield o instanceof Text text ? text.toString() : o;
            }
        };
    }

    private static Map<Object, Object> mapValue(MapVector m, int i)
    {
        Map<Object, Object> out = new LinkedHashMap<>();
        UnionMapReader reader = m.getReader();
        reader.setPosition(i);
        while (reader.next()) {
            Object key = reader.key().readObject();
            Object value = reader.value().readObject();
            out.put(key instanceof Text t ? t.toString() : key, value instanceof Text t ? t.toString() : value);
        }
        return out;
    }

    private static ZoneId zone(String id)
    {
        try {
            return ZoneId.of(id);
        }
        catch (RuntimeException e) {
            return ZoneOffset.UTC;
        }
    }
}
