package io.uqp.workspace.domain.engineering;

import com.google.protobuf.ByteString;
import io.grpc.ChannelCredentials;
import io.grpc.Context;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.StatusRuntimeException;
import io.grpc.TlsChannelCredentials;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import io.uqp.authorization.TableAuthorizer;
import io.uqp.authorization.TableAuthorizer.Access;
import io.uqp.authorization.TableAuthorizer.Decision;
import io.uqp.workspace.TlsHttpClients;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceConfig.SparkConnectConfig;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.DateMilliVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.TimeStampVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowStreamReader;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.util.Text;
import org.apache.spark.connect.proto.Catalog;
import org.apache.spark.connect.proto.ExecutePlanRequest;
import org.apache.spark.connect.proto.ExecutePlanResponse;
import org.apache.spark.connect.proto.Plan;
import org.apache.spark.connect.proto.Relation;
import org.apache.spark.connect.proto.ReleaseSessionRequest;
import org.apache.spark.connect.proto.ReleaseSessionResponse;
import org.apache.spark.connect.proto.SQL;
import org.apache.spark.connect.proto.SetCurrentCatalog;
import org.apache.spark.connect.proto.SetCurrentDatabase;
import org.apache.spark.connect.proto.SparkConnectServiceGrpc;
import org.apache.spark.connect.proto.UserContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.UnifiedJedis;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiConsumer;

import static java.util.concurrent.TimeUnit.SECONDS;

/**
 * Direct Spark Connect 4.0.5 gRPC + Arrow IPC client for Workspace Spark ETL workloads.
 * Bypasses {@code uqp-gateway} so heavy ETL / Iceberg writes utilize fragmented Spark nodes directly, while
 * enforcing 3-layer zero-bypass AuthN/AuthZ:
 * <ol>
 *   <li>Verified Workspace SSO / session user identity ({@link AuthenticatedUser}).</li>
 *   <li>Redis tenant ETL concurrency slot enforcement against {@code sparkQuota} and pool cap.</li>
 *   <li>Same-source table-level AuthZ pre-check against enterprise {@code UQP_AUTHZ_URL}.</li>
 * </ol>
 */
public final class SparkEtlClient
        implements AutoCloseable
{
    private static final Logger log = LoggerFactory.getLogger(SparkEtlClient.class);
    private static final int DEFAULT_PORT = 15002;
    private static final int MAX_MESSAGE_BYTES = 32 << 20;
    private static final String CLIENT_TYPE = "uqp-workspace-etl";
    private static final Metadata.Key<String> AUTHORIZATION = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    private static final String SLOT_PREFIX = "ws:spark:slots:z:";
    private static final String ACQUIRE_SLOT_LUA = """
            local key = KEYS[1]
            local now = tonumber(ARGV[1])
            local maxSlots = tonumber(ARGV[2])
            local execId = ARGV[3]
            local expiresAt = tonumber(ARGV[4])
            local keyTtl = tonumber(ARGV[5])
            redis.call('ZREMRANGEBYSCORE', key, '-inf', now)
            local current = redis.call('ZCARD', key)
            if current >= maxSlots then
              return current
            end
            redis.call('ZADD', key, expiresAt, execId)
            -- All active queries for this tenant share the key. A shorter deadline must not evict longer leases.
            if redis.call('TTL', key) < keyTtl then
              redis.call('EXPIRE', key, keyTtl)
            end
            return -1
            """;

    private final SparkConnectConfig config;
    private final TableAuthorizer authorizer;
    private final UnifiedJedis redis;
    private final ManagedChannel channel;
    private final BufferAllocator allocator;

    public SparkEtlClient(SparkConnectConfig config, String authzUrl, UnifiedJedis redis, HttpClient http)
    {
        this(config, authzUrl, redis, http, null);
    }

    public SparkEtlClient(SparkConnectConfig config, String authzUrl, UnifiedJedis redis, HttpClient http, Path caCertFile)
    {
        this.config = config == null ? SparkConnectConfig.DISABLED : config;
        this.authorizer = new TableAuthorizer(http, authzUrl, Duration.ofSeconds(4), 200_000);
        this.redis = redis;
        if (this.config.enabled()) {
            this.channel = openChannel(this.config.url(), caCertFile);
            this.allocator = new RootAllocator((long) this.config.arrowMemoryMb() * 1024L * 1024L);
        }
        else {
            this.channel = null;
            this.allocator = null;
        }
    }

    SparkEtlClient(ManagedChannel channel, SparkConnectConfig config, String authzUrl, UnifiedJedis redis, HttpClient plainHttp)
    {
        this.config = config;
        this.authorizer = new TableAuthorizer(plainHttp, authzUrl, Duration.ofSeconds(4), 200_000);
        this.redis = redis;
        this.channel = channel;
        this.allocator = new RootAllocator((long) Math.max(32, config.arrowMemoryMb()) * 1024L * 1024L);
    }

    public boolean isEnabled()
    {
        return channel != null;
    }

    public Map<String, Object> status(AuthenticatedUser user)
    {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", isEnabled());
        out.put("url", config.url());
        out.put("tenantSparkQuota", user.identity().sparkQuota());
        out.put("maxPoolConcurrency", config.maxConcurrency());
        long active = 0;
        if (redis != null) {
            try {
                String key = SLOT_PREFIX + user.tenant();
                redis.zremrangeByScore(key, Double.NEGATIVE_INFINITY, (double) Instant.now().getEpochSecond());
                active = redis.zcard(key);
            }
            catch (RuntimeException ignored) {
            }
        }
        out.put("activeSlots", active);
        out.put("healthy", isEnabled() && !channel.isShutdown() && !channel.isTerminated());
        return out;
    }

    public Map<String, Object> executeSql(
            AuthenticatedUser user,
            String sql,
            String schema,
            boolean readOnly,
            int maxRows,
            int timeoutSec)
    {
        return executeSql(user, sql, schema, readOnly, maxRows, timeoutSec, (id, detail) -> {});
    }

    public Map<String, Object> executeSql(
            AuthenticatedUser user,
            String sql,
            String schema,
            boolean readOnly,
            int maxRows,
            int timeoutSec,
            BiConsumer<String, Map<String, Object>> audit)
    {
        if (!isEnabled()) {
            throw new WorkspaceApiException(503, "SPARK_NOT_CONFIGURED", "未配置直连 Spark Connect 服务");
        }
        if (sql == null || sql.isBlank()) {
            throw WorkspaceApiException.badRequest("EMPTY_SQL", "Spark SQL 不能为空");
        }
        // Layer 1 & 2: Check tenant Spark quota & acquire Redis ETL concurrency slot
        int tenantQuota = user.identity().sparkQuota();
        int effectiveCap = tenantQuota > 0 ? Math.min(tenantQuota, config.maxConcurrency()) : 0;
        if (effectiveCap <= 0) {
            throw new WorkspaceApiException(403, "SPARK_QUOTA_ZERO",
                    "租户 " + user.tenant() + " 的 Spark ETL 并发配额为 0，请联系管理员开通");
        }
        // Layer 3: Same-source table-level AuthZ pre-check
        String execId = "spark-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        List<Access> accesses = checkTaskAccess(user.account(), sql, schema, readOnly, execId, audit);
        String database = SparkTableAccess.schema(schema);
        int cap = Math.max(1, Math.min(maxRows <= 0 ? 500 : maxRows, 5000));
        int deadlineSec = Math.max(10, Math.min(timeoutSec <= 0 ? 180 : timeoutSec, 3600));
        acquireSlot(user.tenant(), execId, effectiveCap, deadlineSec + 60);

        long t0 = System.currentTimeMillis();
        String sessionId = UUID.randomUUID().toString();
        UserContext sparkUser = UserContext.newBuilder().setUserId(user.account()).setUserName(user.account()).build();
        Metadata headers = buildAuthHeaders();

        try {
            SparkConnectServiceGrpc.SparkConnectServiceBlockingStub stub = SparkConnectServiceGrpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers));
            // Keep Spark's session defaults identical to the identifiers checked before opening the session.
            for (Catalog setting : List.of(
                    Catalog.newBuilder().setSetCurrentCatalog(SetCurrentCatalog.newBuilder()
                            .setCatalogName(SparkTableAccess.DEFAULT_CATALOG)).build(),
                    Catalog.newBuilder().setSetCurrentDatabase(SetCurrentDatabase.newBuilder().setDbName(database)).build())) {
                Relation context = Relation.newBuilder().setCatalog(setting).build();
                stub.withDeadlineAfter(15, SECONDS)
                        .executePlan(ExecutePlanRequest.newBuilder()
                                .setSessionId(sessionId)
                                .setUserContext(sparkUser)
                                .setClientType(CLIENT_TYPE)
                                .setPlan(Plan.newBuilder().setRoot(context))
                                .build())
                        .forEachRemaining(r -> { });
            }

            Relation query = Relation.newBuilder().setSql(SQL.newBuilder().setQuery(sql.trim())).build();
            List<Map<String, String>> columns = new ArrayList<>();
            List<List<Object>> rows = new ArrayList<>();
            boolean truncated = false;
            try (Context.CancellableContext queryCtx = Context.current().withCancellation();
                    BufferAllocator queryAlloc = allocator.newChildAllocator("spark-" + execId, 0,
                            Math.max(16L * 1024 * 1024, (long) config.arrowMemoryMb() * 1024 * 1024 / 2))) {
                Context prev = queryCtx.attach();
                try {
                    Iterator<ExecutePlanResponse> responses = stub.withDeadlineAfter(deadlineSec, SECONDS)
                            .executePlan(ExecutePlanRequest.newBuilder()
                                    .setSessionId(sessionId)
                                    .setOperationId(UUID.randomUUID().toString())
                                    .setUserContext(sparkUser)
                                    .setClientType(CLIENT_TYPE)
                                    .addTags("uqp-ws-" + execId)
                                    .setPlan(Plan.newBuilder().setRoot(query))
                                    .build());
                    while (responses.hasNext()) {
                        ExecutePlanResponse resp = responses.next();
                        if (resp.hasArrowBatch()) {
                            truncated = readArrowBatch(resp.getArrowBatch().getData(), queryAlloc, columns, rows, cap) || truncated;
                            if (rows.size() >= cap) {
                                truncated = true;
                                queryCtx.cancel(null);
                                break;
                            }
                        }
                    }
                }
                finally {
                    queryCtx.detach(prev);
                }
            }
            long durationMs = Math.max(1L, System.currentTimeMillis() - t0);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", execId);
            result.put("engine", "SPARK");
            result.put("channel", "DIRECT_SPARK_CONNECT");
            result.put("status", "SUCCEEDED");
            result.put("columns", columns);
            result.put("rows", rows);
            result.put("rowCount", rows.size());
            result.put("truncated", truncated);
            result.put("durationMs", durationMs);
            result.put("authorizedTables", accesses.stream().map(SparkEtlClient::fullName).distinct().toList());
            return result;
        }
        catch (StatusRuntimeException e) {
            String desc = e.getStatus().getDescription();
            throw new WorkspaceApiException(502, "SPARK_EXECUTION_ERROR",
                    "Spark Connect 执行失败：" + (desc != null && !desc.isBlank() ? desc : e.getStatus().getCode().name()));
        }
        catch (IOException e) {
            throw new WorkspaceApiException(502, "SPARK_ARROW_ERROR", "解码 Spark Arrow 结果批次失败：" + e.getMessage());
        }
        finally {
            releaseSlot(user.tenant(), execId);
            releaseSessionAsync(sessionId, sparkUser, headers);
        }
    }

    public List<Access> checkTaskAccess(String account, String sql, String schema, boolean readOnly,
            String id, BiConsumer<String, Map<String, Object>> audit)
    {
        List<Access> accesses = List.of();
        try {
            accesses = SparkTableAccess.analyze(sql, schema, config.catalogPermissions(), readOnly);
            authorizeTables(account, accesses);
        }
        catch (WorkspaceApiException e) {
            audit.accept(id, Map.of("decision", e.code(), "tables", accesses));
            throw e;
        }
        audit.accept(id, Map.of("decision", "ALLOW", "tables", accesses));
        return accesses;
    }

    private static String fullName(Access table)
    {
        return table.permissionName() + "." + table.schema() + "." + table.table();
    }

    void authorizeTables(String account, List<Access> accesses)
    {
        try {
            List<String> denied = authorizer.authorize(account, accesses).stream()
                    .filter(decision -> !decision.allowed())
                    .map(Decision::access)
                    .map(table -> fullName(table) + (table.write() ? "(WRITE)" : "(READ)"))
                    .toList();
            if (!denied.isEmpty()) {
                throw WorkspaceApiException.forbidden("TABLE_DENIED", "没有这些表的权限：" + String.join(", ", denied));
            }
        }
        catch (IOException e) {
            throw new WorkspaceApiException(503, "AUTHZ_UNAVAILABLE", "企业权限中心不可用，无法校验 Spark 表权限");
        }
    }

    private void acquireSlot(String tenant, String execId, int maxSlots, int ttlSec)
    {
        if (redis == null) {
            return;
        }
        String key = SLOT_PREFIX + tenant;
        long now = Instant.now().getEpochSecond();
        long expiresAt = now + Math.max(60, ttlSec);
        long keyTtl = Math.max(120, ttlSec + 60);
        try {
            Object raw = redis.eval(ACQUIRE_SLOT_LUA, List.of(key), List.of(
                    Long.toString(now),
                    Integer.toString(maxSlots),
                    execId,
                    Long.toString(expiresAt),
                    Long.toString(keyTtl)));
            long res = raw instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(raw));
            if (res >= 0) {
                throw new WorkspaceApiException(429, "SPARK_ETL_CONCURRENCY_FULL",
                        "租户 " + tenant + " 的 Spark ETL 并发槽位已满（" + res + "/" + maxSlots + "），请稍后重试");
            }
        }
        catch (WorkspaceApiException e) {
            throw e;
        }
        catch (RuntimeException e) {
            log.warn("Redis Spark slot acquire failed (fail-closed) for tenant={}: {}", tenant, e.getMessage());
            throw new WorkspaceApiException(503, "SPARK_SLOT_UNAVAILABLE", "并发槽位协调服务（Redis）暂不可用，出于保护策略拒绝提交 Spark ETL");
        }
    }

    private void releaseSlot(String tenant, String execId)
    {
        if (redis == null) {
            return;
        }
        try {
            redis.zrem(SLOT_PREFIX + tenant, execId);
        }
        catch (RuntimeException ignored) {
        }
    }

    private Metadata buildAuthHeaders()
    {
        Metadata headers = new Metadata();
        Path tokenFile = config.tokenFile();
        if (tokenFile != null && Files.isRegularFile(tokenFile)) {
            try {
                String secret = Files.readString(tokenFile, StandardCharsets.UTF_8).trim();
                if (!secret.isEmpty()) {
                    headers.put(AUTHORIZATION, "Bearer " + secret);
                }
            }
            catch (IOException e) {
                log.warn("Could not read Spark Connect token file {}: {}", tokenFile, e.getMessage());
            }
        }
        return headers;
    }

    private boolean readArrowBatch(
            ByteString batch,
            BufferAllocator queryAlloc,
            List<Map<String, String>> columns,
            List<List<Object>> rows,
            int maxRows)
            throws IOException
    {
        boolean truncated = false;
        try (ArrowStreamReader reader = new ArrowStreamReader(batch.newInput(), queryAlloc)) {
            VectorSchemaRoot root = reader.getVectorSchemaRoot();
            if (columns.isEmpty()) {
                for (Field f : root.getSchema().getFields()) {
                    columns.add(Map.of("name", f.getName(), "type", arrowTypeLabel(f.getType())));
                }
            }
            while (reader.loadNextBatch()) {
                List<FieldVector> vectors = root.getFieldVectors();
                int count = root.getRowCount();
                for (int r = 0; r < count; r++) {
                    if (rows.size() >= maxRows) {
                        truncated = true;
                        return true;
                    }
                    List<Object> row = new ArrayList<>(vectors.size());
                    for (FieldVector v : vectors) {
                        row.add(readArrowValue(v, r));
                    }
                    rows.add(row);
                }
            }
        }
        return truncated;
    }

    private static String arrowTypeLabel(ArrowType t)
    {
        return switch (t) {
            case ArrowType.Int _ -> "bigint";
            case ArrowType.FloatingPoint _ -> "double";
            case ArrowType.Bool _ -> "boolean";
            case ArrowType.Decimal _ -> "decimal";
            case ArrowType.Date _ -> "date";
            case ArrowType.Timestamp _ -> "timestamp";
            default -> "varchar";
        };
    }

    private static Object readArrowValue(FieldVector v, int idx)
    {
        if (v.isNull(idx)) {
            return null;
        }
        if (v instanceof TimeStampVector ts && ts.getField().getType() instanceof ArrowType.Timestamp t) {
            long raw = ts.get(idx);
            Instant inst = switch (t.getUnit()) {
                case SECOND -> Instant.ofEpochSecond(raw);
                case MILLISECOND -> Instant.ofEpochMilli(raw);
                case MICROSECOND -> Instant.ofEpochSecond(Math.floorDiv(raw, 1_000_000L), Math.floorMod(raw, 1_000_000L) * 1000L);
                case NANOSECOND -> Instant.ofEpochSecond(Math.floorDiv(raw, 1_000_000_000L), Math.floorMod(raw, 1_000_000_000L));
            };
            return inst.toString();
        }
        return switch (v) {
            case DateDayVector d -> LocalDate.ofEpochDay(d.get(idx)).toString();
            case DateMilliVector d -> LocalDateTime.ofEpochSecond(Math.floorDiv(d.get(idx), 1000L), 0, ZoneOffset.UTC).toLocalDate().toString();
            default -> {
                Object o = v.getObject(idx);
                yield o instanceof Text text ? text.toString() : o;
            }
        };
    }

    private void releaseSessionAsync(String sessionId, UserContext sparkUser, Metadata headers)
    {
        try {
            Context.current().fork().run(() -> SparkConnectServiceGrpc.newStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
                    .withDeadlineAfter(10, SECONDS)
                    .releaseSession(
                            ReleaseSessionRequest.newBuilder().setSessionId(sessionId).setUserContext(sparkUser).setClientType(CLIENT_TYPE).build(),
                            new StreamObserver<>()
                            {
                                @Override public void onNext(ReleaseSessionResponse value) {}
                                @Override public void onError(Throwable t) {}
                                @Override public void onCompleted() {}
                            }));
        }
        catch (RuntimeException ignored) {
        }
    }

    private static ManagedChannel openChannel(String url, Path caCertFile)
    {
        if (!url.startsWith("sc://")) {
            throw new IllegalArgumentException("Spark Connect URL must start with sc://, got " + url);
        }
        String rest = url.substring("sc://".length());
        int slash = rest.indexOf('/');
        String authority = slash < 0 ? rest : rest.substring(0, slash);
        URI uri = URI.create("sc://" + authority);
        int port = uri.getPort() > 0 ? uri.getPort() : DEFAULT_PORT;
        boolean tls = slash >= 0 && rest.substring(slash).toLowerCase(Locale.ROOT).contains(";use_ssl=true");
        ChannelCredentials creds;
        if (tls) {
            if (caCertFile != null && Files.isRegularFile(caCertFile)) {
                creds = TlsChannelCredentials.newBuilder()
                        .trustManager(TlsHttpClients.combinedTrustManager(caCertFile))
                        .build();
            }
            else {
                creds = TlsChannelCredentials.create();
            }
        }
        else {
            creds = InsecureChannelCredentials.create();
        }
        return Grpc.newChannelBuilderForAddress(uri.getHost(), port, creds)
                .maxInboundMessageSize(MAX_MESSAGE_BYTES)
                .userAgent(CLIENT_TYPE)
                .build();
    }

    @Override
    public void close()
    {
        if (channel != null) {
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
        }
        if (allocator != null) {
            try {
                allocator.close();
            }
            catch (RuntimeException ignored) {
            }
        }
    }
}
