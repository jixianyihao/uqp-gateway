package io.uqp.adapter;

import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import com.google.rpc.Code;
import com.google.rpc.ErrorInfo;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.protobuf.StatusProto;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import io.uqp.adapter.QueryEngineDriver.ColumnDef;
import io.uqp.adapter.QueryEngineDriver.ExecutionRequest;
import io.uqp.adapter.QueryEngineDriver.ResultSink;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.Float4Vector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.SmallIntVector;
import org.apache.arrow.vector.TimeStampMicroTZVector;
import org.apache.arrow.vector.TimeStampMicroVector;
import org.apache.arrow.vector.TinyIntVector;
import org.apache.arrow.vector.VarBinaryVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.impl.UnionListWriter;
import org.apache.arrow.vector.ipc.ArrowStreamWriter;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.TimeUnit;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;
import org.apache.spark.connect.proto.DataType;
import org.apache.spark.connect.proto.ExecutePlanRequest;
import org.apache.spark.connect.proto.ExecutePlanResponse;
import org.apache.spark.connect.proto.Expression;
import org.apache.spark.connect.proto.InterruptRequest;
import org.apache.spark.connect.proto.InterruptResponse;
import org.apache.spark.connect.proto.ReleaseSessionRequest;
import org.apache.spark.connect.proto.ReleaseSessionResponse;
import org.apache.spark.connect.proto.SparkConnectServiceGrpc;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import static io.uqp.adapter.TestAdapter.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Spark driver against an in-process Spark Connect stand-in that answers with real Arrow IPC batches. */
class SparkConnectDriverTest
{
    private static final Metadata.Key<String> AUTHORIZATION = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

    private final List<ExecutePlanRequest> executes = new CopyOnWriteArrayList<>();
    private final List<InterruptRequest> interrupts = new CopyOnWriteArrayList<>();
    private final List<ReleaseSessionRequest> releases = new CopyOnWriteArrayList<>();
    private final List<String> authorizations = new CopyOnWriteArrayList<>();
    private final CountDownLatch hanging = new CountDownLatch(1);
    private final BufferAllocator allocator = new RootAllocator();
    private final ExecutorService serverThreads = Executors.newCachedThreadPool();
    private volatile String expectedToken = "t0ken";
    private Server server;
    private ManagedChannel channel;
    private SparkConnectDriver driver;

    @BeforeEach
    void startServer()
            throws Exception
    {
        String name = "spark-" + UUID.randomUUID();
        ServerInterceptor auth = new ServerInterceptor()
        {
            @Override
            public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers, ServerCallHandler<Q, R> next)
            {
                String authorization = headers.get(AUTHORIZATION);
                authorizations.add(String.valueOf(authorization));
                if (!("Bearer " + expectedToken).equals(authorization)) {
                    call.close(Status.UNAUTHENTICATED.withDescription("Invalid authentication token"), new Metadata());
                    return new ServerCall.Listener<>() {};
                }
                return next.startCall(call, headers);
            }
        };
        server = InProcessServerBuilder.forName(name)
                .executor(serverThreads)
                .addService(ServerInterceptors.intercept(new FakeSpark(), auth))
                .build()
                .start();
        channel = InProcessChannelBuilder.forName(name).build();
        driver = new SparkConnectDriver(channel, () -> "t0ken", 64L << 20);
    }

    @AfterEach
    void stopServer()
            throws InterruptedException
    {
        driver.close();
        server.shutdownNow();
        // a canceled call's handler may still be building a batch; its Arrow memory must be back before the check
        serverThreads.shutdown();
        assertTrue(serverThreads.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS));
        allocator.close();
    }

    private static ExecutionRequest request(String queryId, String sql, String schema, List<Object> params)
    {
        return new ExecutionRequest(queryId, "30", "c30", schema, sql, params, "alice", "ADHOC", false, 60, 0);
    }

    @Test
    void explicitCaAutoEnablesTlsEvenWithoutUseSslParam(@TempDir Path dir)
            throws Exception
    {
        Path missingCa = dir.resolve("missing.pem");
        assertThrows(UncheckedIOException.class,
                () -> new SparkConnectDriver("sc://localhost:15002/;use_ssl=true", () -> "", 1L << 20, missingCa));
        // When UQP_SPARK_CA_FILE is set without ;use_ssl=true, TLS is auto-enabled and the CA file is loaded (never silently plaintext).
        assertThrows(UncheckedIOException.class,
                () -> new SparkConnectDriver("sc://localhost:15002", () -> "", 1L << 20, missingCa));
        TestTls validCa = TestTls.create(dir, "spark-ca");
        try (SparkConnectDriver ignored = new SparkConnectDriver("sc://localhost:15002", () -> "", 1L << 20, validCa.certificatePem())) {
            // Valid CA auto-enables TLS cleanly even when ;use_ssl=true is omitted.
        }
        try (SparkConnectDriver ignored = new SparkConnectDriver("sc://localhost:15002", () -> "", 1L << 20, null)) {
            // A plaintext endpoint opens when no CA file is configured.
        }
    }

    @Test
    void readOnlyGuardRejectsNestedCommentBypassLineContinuationHashAndReflection()
    {
        assertTrue(SparkConnectDriver.isReadOnlySql("SELECT * FROM sales.orders"));
        assertTrue(SparkConnectDriver.isReadOnlySql("/* single comment */ WITH x AS (SELECT 1) SELECT * FROM x"));
        assertTrue(SparkConnectDriver.isReadOnlySql("SHOW CREATE TABLE sales.orders"));
        assertTrue(SparkConnectDriver.isReadOnlySql("SELECT 'reflect(1)' FROM sales.orders"));
        // Nested block comments (depth > 1) are rejected
        assertFalse(SparkConnectDriver.isReadOnlySql("/* outer /* inner */ */ WITH x AS (SELECT 1) SELECT * FROM x"));
        assertFalse(SparkConnectDriver.isReadOnlySql("/* /* */ SELECT 1 */ DROP TABLE prod.users"));
        // Spark -- line continuation with trailing backslash is rejected
        assertFalse(SparkConnectDriver.isReadOnlySql("-- note \\\nSELECT 1"));
        assertFalse(SparkConnectDriver.isReadOnlySql("-- note \\\r\nSELECT 1"));
        // # is NOT a comment in Spark SQL
        assertFalse(SparkConnectDriver.isReadOnlySql("# comment\nSELECT 1"));
        assertFalse(SparkConnectDriver.isReadOnlySql("SELECT 1 # ; DROP TABLE prod.t"));
        // Reflection RCE functions and TRANSFORM are rejected
        assertFalse(SparkConnectDriver.isReadOnlySql("SELECT reflect('java.lang.Runtime', 'getRuntime')"));
        assertFalse(SparkConnectDriver.isReadOnlySql("SELECT java_method('java.lang.Runtime', 'getRuntime')"));
        assertFalse(SparkConnectDriver.isReadOnlySql("SELECT `reflect`('java.lang.Runtime', 'getRuntime')"));
        assertFalse(SparkConnectDriver.isReadOnlySql("SELECT REFLECT /* c */ ('java.lang.Runtime', 'getRuntime')"));
        assertFalse(SparkConnectDriver.isReadOnlySql("SELECT TRANSFORM(a) USING 'cat' AS (b) FROM t"));
        // Writes across all leading query shapes
        assertFalse(SparkConnectDriver.isReadOnlySql("INSERT INTO prod.t SELECT 1"));
        assertFalse(SparkConnectDriver.isReadOnlySql("EXPLAIN ANALYZE SELECT 1"));
        assertFalse(SparkConnectDriver.isReadOnlySql("EXPLAIN INSERT INTO prod.t SELECT 1"));
        assertFalse(SparkConnectDriver.isReadOnlySql("WITH x AS (SELECT 1) DELETE FROM prod.t"));
        assertFalse(SparkConnectDriver.isReadOnlySql("WITH x AS (SELECT 1) (INSERT INTO prod.t SELECT * FROM x)"));
        assertFalse(SparkConnectDriver.isReadOnlySql("SELECT 1; DROP TABLE prod.t"));
        assertFalse(SparkConnectDriver.isReadOnlySql("SELECT 'a\\' ; DROP TABLE x'"));
    }

    @Test
    void reflectionCallsAndUnsafeCommentsAreBlockedEvenInWriteMode()
    {
        for (String sql : List.of(
                "SELECT reflect('java.lang.Runtime', 'getRuntime')",
                "SELECT JAVA_METHOD('java.lang.Runtime', 'getRuntime')",
                "SELECT `reflect`('java.lang.Runtime', 'getRuntime')")) {
            Sink sink = new Sink();
            driver.execute(request("q-reflect", sql, null, List.of()), null, sink);
            assertEquals("UNSUPPORTED_STATEMENT", sink.errorName, sql);
        }
        for (String sql : List.of(
                "-- note \\\nSET spark.sql.ansi.enabled=false",
                "-- note \\\r\nSELECT 1",
                "/* outer /* inner */ */ SET spark.sql.ansi.enabled=false",
                "DROP TEMPORARY VIEW v")) {
            Sink sink = new Sink();
            driver.execute(request("q-unsafe", sql, null, List.of()), null, sink);
            assertEquals("SESSION_STATEMENT", sink.errorName, sql);
        }
        assertTrue(executes.isEmpty());
    }

    @Test
    void perQueryArrowAllocatorLimitIsBounded()
    {
        assertEquals(32L << 20, SparkConnectDriver.perQueryArrowLimit(128L << 20, 16));
        assertEquals(32L << 20, SparkConnectDriver.perQueryArrowLimit(128L << 20, 4));
        assertEquals(64L << 20, SparkConnectDriver.perQueryArrowLimit(128L << 20, 2));
        assertEquals(64L << 20, SparkConnectDriver.perQueryArrowLimit(128L << 20, 1));
        assertEquals(16L << 20, SparkConnectDriver.perQueryArrowLimit(32L << 20, 4));
        assertEquals(16L << 20, driver.perQueryArrowLimit());
    }

    /** Spark Connect as the driver sees it: Arrow batches for queries, Interrupt and ReleaseSession. */
    private final class FakeSpark
            extends SparkConnectServiceGrpc.SparkConnectServiceImplBase
    {
        @Override
        public void executePlan(ExecutePlanRequest request, StreamObserver<ExecutePlanResponse> observer)
        {
            executes.add(request);
            ServerCallStreamObserver<ExecutePlanResponse> out = (ServerCallStreamObserver<ExecutePlanResponse>) observer;
            if (request.getPlan().getRoot().hasCatalog()) {
                out.onNext(arrow(new Schema(List.of()), root -> root.setRowCount(0)));
                out.onCompleted();
                return;
            }
            String sql = request.getPlan().getRoot().getSql().getQuery();
            try {
                switch (sql) {
                    case "SELECT typed" -> {
                        out.onNext(ExecutePlanResponse.newBuilder().setSchema(DataType.getDefaultInstance()).build());
                        out.onNext(arrow(typedSchema(), SparkConnectDriverTest::fillTyped));
                        out.onNext(ExecutePlanResponse.newBuilder().setResultComplete(ExecutePlanResponse.ResultComplete.getDefaultInstance()).build());
                        out.onCompleted();
                    }
                    case "SELECT many" -> {
                        Schema schema = new Schema(List.of(Field.nullable("id", new ArrowType.Int(64, true))));
                        for (int b = 0; b < 50 && !out.isCancelled(); b++) {
                            int first = b * 100;
                            out.onNext(arrow(schema, root -> {
                                BigIntVector id = (BigIntVector) root.getVector("id");
                                for (int i = 0; i < 100; i++) {
                                    id.setSafe(i, first + i);
                                }
                                root.setRowCount(100);
                            }));
                        }
                        out.onCompleted();
                    }
                    case "SELECT empty" -> {
                        out.onNext(arrow(new Schema(List.of(Field.nullable("n", new ArrowType.Int(32, true)))), root -> root.setRowCount(0)));
                        out.onCompleted();
                    }
                    case "SELECT hang" -> {
                        hanging.countDown();
                        while (!out.isCancelled()) {
                            Thread.sleep(5);
                        }
                    }
                    case "SELECT bad" -> observer.onError(StatusProto.toStatusRuntimeException(com.google.rpc.Status.newBuilder()
                            .setCode(Code.INTERNAL.getNumber())
                            .setMessage("[TABLE_OR_VIEW_NOT_FOUND] The table or view `nope` cannot be found.")
                            .addDetails(Any.pack(ErrorInfo.newBuilder()
                                    .setReason("org.apache.spark.sql.AnalysisException")
                                    .setDomain("org.apache.spark")
                                    .putMetadata("errorClass", "TABLE_OR_VIEW_NOT_FOUND")
                                    .build()))
                            .build()));
                    default -> {
                        // parameters come back as one row of text
                        Schema schema = new Schema(List.of(Field.nullable("args", ArrowType.Utf8.INSTANCE)));
                        String args = request.getPlan().getRoot().getSql().getPosArgumentsList().toString();
                        out.onNext(arrow(schema, root -> {
                            ((VarCharVector) root.getVector("args")).setSafe(0, args.getBytes(StandardCharsets.UTF_8));
                            root.setRowCount(1);
                        }));
                        out.onCompleted();
                    }
                }
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            catch (StatusRuntimeException e) {
                // the client went away
            }
        }

        @Override
        public void interrupt(InterruptRequest request, StreamObserver<InterruptResponse> observer)
        {
            interrupts.add(request);
            observer.onNext(InterruptResponse.newBuilder().setSessionId(request.getSessionId()).addInterruptedIds(request.getOperationId()).build());
            observer.onCompleted();
        }

        @Override
        public void releaseSession(ReleaseSessionRequest request, StreamObserver<ReleaseSessionResponse> observer)
        {
            releases.add(request);
            observer.onNext(ReleaseSessionResponse.newBuilder().setSessionId(request.getSessionId()).build());
            observer.onCompleted();
        }
    }

    private ExecutePlanResponse arrow(Schema schema, Consumer<VectorSchemaRoot> fill)
    {
        try (VectorSchemaRoot root = VectorSchemaRoot.create(schema, allocator)) {
            root.allocateNew();
            fill.accept(root);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ArrowStreamWriter writer = new ArrowStreamWriter(root, null, Channels.newChannel(bytes))) {
                writer.start();
                writer.writeBatch();
                writer.end();
            }
            return ExecutePlanResponse.newBuilder()
                    .setArrowBatch(ExecutePlanResponse.ArrowBatch.newBuilder().setRowCount(root.getRowCount()).setData(ByteString.copyFrom(bytes.toByteArray())))
                    .build();
        }
        catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The Arrow schema Spark writes for tinyint .. timestamp, plus an array column. */
    private static Schema typedSchema()
    {
        return new Schema(List.of(
                Field.nullable("b", new ArrowType.Int(8, true)),
                Field.nullable("s", new ArrowType.Int(16, true)),
                Field.nullable("i", new ArrowType.Int(32, true)),
                Field.nullable("l", new ArrowType.Int(64, true)),
                Field.nullable("f", new ArrowType.FloatingPoint(FloatingPointPrecision.SINGLE)),
                Field.nullable("d", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)),
                Field.nullable("dec", new ArrowType.Decimal(12, 2, 128)),
                Field.nullable("str", ArrowType.Utf8.INSTANCE),
                Field.nullable("bin", ArrowType.Binary.INSTANCE),
                Field.nullable("ok", ArrowType.Bool.INSTANCE),
                Field.nullable("dt", new ArrowType.Date(org.apache.arrow.vector.types.DateUnit.DAY)),
                Field.nullable("ntz", new ArrowType.Timestamp(TimeUnit.MICROSECOND, null)),
                Field.nullable("ts", new ArrowType.Timestamp(TimeUnit.MICROSECOND, "Asia/Shanghai")),
                new Field("arr", FieldType.nullable(new ArrowType.List()), List.of(Field.nullable("element", new ArrowType.Int(64, true))))));
    }

    private static void fillTyped(VectorSchemaRoot root)
    {
        ((TinyIntVector) root.getVector("b")).setSafe(0, -5);
        ((SmallIntVector) root.getVector("s")).setSafe(0, 300);
        ((IntVector) root.getVector("i")).setSafe(0, 70_000);
        ((BigIntVector) root.getVector("l")).setSafe(0, 5_000_000_000L);
        ((Float4Vector) root.getVector("f")).setSafe(0, 1.5f);
        ((Float8Vector) root.getVector("d")).setSafe(0, 2.25d);
        ((DecimalVector) root.getVector("dec")).setSafe(0, new BigDecimal("98500.50"));
        ((VarCharVector) root.getVector("str")).setSafe(0, "东区".getBytes(StandardCharsets.UTF_8));
        ((VarBinaryVector) root.getVector("bin")).setSafe(0, new byte[] {1, 2});
        ((BitVector) root.getVector("ok")).setSafe(0, 1);
        ((DateDayVector) root.getVector("dt")).setSafe(0, 20_787);
        // 2026-12-01 10:20:30.123456 (UTC instant 02:20:30.123456 for the zoned column)
        ((TimeStampMicroVector) root.getVector("ntz")).setSafe(0, 1_796_120_430_123_456L);
        ((TimeStampMicroTZVector) root.getVector("ts")).setSafe(0, 1_796_091_630_123_456L);
        UnionListWriter list = ((ListVector) root.getVector("arr")).getWriter();
        list.setPosition(0);
        list.startList();
        list.writeBigInt(1L);
        list.writeBigInt(2L);
        list.endList();
        // second row: all nulls
        for (var v : root.getFieldVectors()) {
            v.setNull(1);
        }
        root.setRowCount(2);
    }

    /** Collects what the driver hands the shell; can stop after N rows. */
    private static final class Sink
            implements ResultSink
    {
        final List<List<Object>> rows = new CopyOnWriteArrayList<>();
        volatile List<ColumnDef> columns;
        volatile int stopAfter = Integer.MAX_VALUE;
        volatile boolean stopped;
        volatile boolean completed;
        volatile String errorName;
        volatile String error;

        @Override
        public void onColumns(List<ColumnDef> columns)
        {
            this.columns = columns;
        }

        @Override
        public boolean onRow(List<Object> row)
        {
            rows.add(row);
            if (rows.size() >= stopAfter) {
                stopped = true;
                return false;
            }
            return true;
        }

        @Override
        public void onCompleted(long cpuTimeMs)
        {
            completed = true;
        }

        @Override
        public void onFailed(String errorName, String message)
        {
            this.errorName = errorName;
            this.error = message;
        }

        @Override
        public boolean isCancelled()
        {
            return stopped;
        }
    }

    @Test
    void typedRowsInTheSessionSchemaWithTheSharedToken()
            throws Exception
    {
        // Spark types map to Trino types; X-Trino-Schema becomes the session database; the token is a bearer token
        Sink sink = new Sink();
        driver.execute(request("q1", "SELECT typed", "sales", List.of()), null, sink);

        assertTrue(sink.completed, sink.error);
        assertEquals(List.of("tinyint", "smallint", "integer", "bigint", "real", "double", "decimal(12,2)", "varchar", "varbinary",
                        "boolean", "date", "timestamp(6)", "timestamp(6) with time zone", "varchar"),
                sink.columns.stream().map(c -> c.type().displayName()).toList());
        assertEquals(List.of(-5, 300, 70_000, 5_000_000_000L, 1.5f, 2.25d, "98500.50", "东区", "AQI=", true, "2026-11-30",
                "2026-12-01 10:20:30.123456", "2026-12-01 10:20:30.123456 Asia/Shanghai", "[1,2]"), sink.rows.get(0));
        assertEquals(Arrays.asList(new Object[14]), sink.rows.get(1));

        assertEquals(2, executes.size());
        ExecutePlanRequest use = executes.get(0);
        ExecutePlanRequest query = executes.get(1);
        assertEquals("sales", use.getPlan().getRoot().getCatalog().getSetCurrentDatabase().getDbName());
        assertEquals(use.getSessionId(), query.getSessionId(), "the schema is set in the query's own session");
        assertEquals("alice", query.getUserContext().getUserId());
        assertEquals(List.of("uqp-q1"), query.getTagsList());
        assertEquals("uqp-adapter", query.getClientType());
        assertEquals(36, query.getOperationId().length());
        await(() -> releases.size() == 1, "the session is released");
        assertEquals(query.getSessionId(), releases.getFirst().getSessionId());
        assertTrue(authorizations.stream().allMatch("Bearer t0ken"::equals), authorizations.toString());
    }

    @Test
    void everyQueryRunsInANewSession()
            throws Exception
    {
        // session state (SET, temp views, current database) can never reach another query
        Sink first = new Sink();
        driver.execute(request("q1", "SELECT empty", null, List.of()), null, first);
        Sink second = new Sink();
        driver.execute(request("q2", "SELECT empty", null, List.of()), null, second);
        assertTrue(first.completed && second.completed);
        assertEquals(List.of("integer"), first.columns.stream().map(c -> c.type().displayName()).toList());
        assertTrue(first.rows.isEmpty());
        assertEquals(2, executes.size(), "no schema call without X-Trino-Schema");
        assertFalse(executes.get(0).getSessionId().equals(executes.get(1).getSessionId()));
        await(() -> releases.size() == 2, "both sessions are released");
    }

    @Test
    void cancelInterruptsTheOperationAndReleasesTheSession()
            throws Exception
    {
        Sink sink = new Sink();
        Thread running = Thread.ofVirtual().start(() -> driver.execute(request("q-cancel", "SELECT hang", null, List.of()), null, sink));
        assertTrue(hanging.await(10, java.util.concurrent.TimeUnit.SECONDS));

        sink.stopped = true;
        driver.cancel("q-cancel");
        running.join(5_000);
        assertFalse(running.isAlive(), "execute returns once canceled");
        assertEquals(1, interrupts.size());
        InterruptRequest interrupt = interrupts.getFirst();
        assertEquals(InterruptRequest.InterruptType.INTERRUPT_TYPE_OPERATION_ID, interrupt.getInterruptType());
        assertEquals(executes.getFirst().getOperationId(), interrupt.getOperationId());
        assertEquals(executes.getFirst().getSessionId(), interrupt.getSessionId());
        await(() -> releases.size() == 1, "the session is released, which also stops anything left in it");
        assertNull(sink.error, "a canceled query reports nothing more");
        assertFalse(sink.completed);
    }

    @Test
    void refusedRowStopsTheEngineWork()
            throws Exception
    {
        // the shell refuses a row on cancel or result limit: the driver interrupts the operation and stops reading
        Sink sink = new Sink();
        sink.stopAfter = 10;
        driver.execute(request("q-stop", "SELECT many", null, List.of()), null, sink);
        assertEquals(10, sink.rows.size());
        assertFalse(sink.completed);
        assertEquals(1, interrupts.size());
        assertEquals(executes.getFirst().getOperationId(), interrupts.getFirst().getOperationId());
        await(() -> releases.size() == 1, "the session is released");
    }

    @Test
    void streamsManyBatchesInOrder()
    {
        Sink sink = new Sink();
        driver.execute(request("q-many", "SELECT many", null, List.of()), null, sink);
        assertTrue(sink.completed, sink.error);
        assertEquals(5_000, sink.rows.size());
        for (int i = 0; i < 5_000; i++) {
            assertEquals((long) i, sink.rows.get(i).getFirst());
        }
    }

    @Test
    void sparkErrorsBecomeTrinoErrorNames()
    {
        Sink missing = new Sink();
        driver.execute(request("q-bad", "SELECT bad", null, List.of()), null, missing);
        assertEquals("TABLE_NOT_FOUND", missing.errorName);
        assertTrue(missing.error.contains("cannot be found"), missing.error);

        expectedToken = "rotated";
        Sink refused = new Sink();
        driver.execute(request("q-auth", "SELECT 1", null, List.of()), null, refused);
        assertEquals("SPARK_UNAVAILABLE", refused.errorName);
        assertTrue(refused.error.contains("连接凭证"), refused.error);

        assertEquals("SYNTAX_ERROR", SparkConnectDriver.errorName(new StatusRuntimeException(
                Status.INTERNAL.withDescription("[PARSE_SYNTAX_ERROR] Syntax error at or near 'FORM'. SQLSTATE: 42601"))));
        assertEquals("SPARK_UNAVAILABLE", SparkConnectDriver.errorName(new StatusRuntimeException(Status.UNAVAILABLE)));
        assertEquals("SPARK_EXECUTION_ERROR", SparkConnectDriver.errorName(new StatusRuntimeException(Status.INTERNAL.withDescription("boom"))));
    }

    @Test
    void sessionStatementsAreRefusedBeforeReachingSpark()
    {
        // LLD §5.4
        for (String sql : List.of("SET spark.sql.ansi.enabled=false", "  use sales", "BEGIN", "CREATE TEMP VIEW v AS SELECT 1",
                "create or replace global temporary view v as select 1", "ADD JAR /tmp/x.jar", "CACHE TABLE t", "/* c */ -- x\n RESET")) {
            Sink sink = new Sink();
            driver.execute(request("q-session", sql, null, List.of()), null, sink);
            assertEquals("SESSION_STATEMENT", sink.errorName, sql);
        }
        assertTrue(executes.isEmpty());
        assertFalse(SparkConnectDriver.isSessionStatement("SELECT 'SET'"));
        assertFalse(SparkConnectDriver.isSessionStatement("CREATE TABLE t AS SELECT 1"));
        assertFalse(SparkConnectDriver.isSessionStatement("(SELECT 1)"));
        assertFalse(SparkConnectDriver.isSessionStatement("/* SET */ SELECT 1"));
    }

    @Test
    void parametersBecomeSparkLiterals()
    {
        List<Expression> literals = SparkConnectDriver.parameters(Arrays.asList(41, 5_000_000_000L, "x", null, 1.5d, true, new BigDecimal("12.30")));
        assertEquals(41, literals.get(0).getLiteral().getInteger());
        assertEquals(5_000_000_000L, literals.get(1).getLiteral().getLong());
        assertEquals("x", literals.get(2).getLiteral().getString());
        assertTrue(literals.get(3).getLiteral().hasNull());
        assertEquals(1.5d, literals.get(4).getLiteral().getDouble());
        assertTrue(literals.get(5).getLiteral().getBoolean());
        assertEquals("12.30", literals.get(6).getLiteral().getDecimal().getValue());
        assertEquals(2, literals.get(6).getLiteral().getDecimal().getScale());
        assertThrows(IllegalArgumentException.class, () -> SparkConnectDriver.parameters(List.of(List.of(1))));

        Sink sink = new Sink();
        driver.execute(request("q-params", "SELECT ? + 1, ?", null, List.of(41, "x")), null, sink);
        assertTrue(sink.completed, sink.error);
        assertTrue(String.valueOf(sink.rows.getFirst().getFirst()).contains("integer: 41"), sink.rows.toString());

        Sink bad = new Sink();
        driver.execute(request("q-bad-params", "SELECT ?", null, List.of(List.of(1))), null, bad);
        assertEquals("INVALID_PARAMS", bad.errorName);
    }

    @Test
    void connectUrls()
    {
        assertEquals(new SparkConnectDriver.Target("uqp-spark-connect.uqp.svc.cluster.local", 15002, false),
                SparkConnectDriver.Target.parse("sc://uqp-spark-connect.uqp.svc.cluster.local:15002"));
        assertEquals(new SparkConnectDriver.Target("scs", 15002, false), SparkConnectDriver.Target.parse("sc://scs"));
        assertEquals(new SparkConnectDriver.Target("scs", 443, true), SparkConnectDriver.Target.parse("sc://scs:443/;use_ssl=true"));
        assertThrows(IllegalArgumentException.class, () -> SparkConnectDriver.Target.parse("http://scs:15002"));
    }

    @Test
    void arrowTypesMapToTrinoTypes()
    {
        assertEquals(TrinoType.SMALLINT, SparkConnectDriver.trinoType(Field.nullable("u8", new ArrowType.Int(8, false))));
        assertEquals(TrinoType.decimal(20, 0), SparkConnectDriver.trinoType(Field.nullable("u64", new ArrowType.Int(64, false))));
        assertEquals(TrinoType.VARCHAR, SparkConnectDriver.trinoType(Field.nullable("big", new ArrowType.Decimal(76, 0, 256))));
        assertEquals(TrinoType.time(6), SparkConnectDriver.trinoType(Field.nullable("t", new ArrowType.Time(TimeUnit.MICROSECOND, 64))));
        assertEquals(TrinoType.timestamp(3), SparkConnectDriver.trinoType(Field.nullable("ms", new ArrowType.Timestamp(TimeUnit.MILLISECOND, null))));
        assertEquals(TrinoType.VARCHAR, SparkConnectDriver.trinoType(Field.nullable("n", ArrowType.Null.INSTANCE)));
        assertEquals(TrinoType.VARCHAR, SparkConnectDriver.trinoType(Field.nullable("iv", new ArrowType.Duration(TimeUnit.MICROSECOND))));
        List<ArrowType> seen = new ArrayList<>();
        typedSchema().getFields().forEach(f -> seen.add(f.getType()));
        assertEquals(14, seen.size());
    }
}
