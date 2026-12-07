package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.db.Rows;
import io.uqp.console.db.Sql;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Request;
import io.uqp.console.http.Router;
import io.uqp.console.tenant.TrinoBackstop;
import io.uqp.console.tenant.TrinoBackstop.Cluster;
import io.uqp.console.tenant.TrinoBackstop.Numbers;
import io.uqp.console.tenant.TrinoBackstop.Part;
import io.uqp.console.tenant.TrinoBackstopWriter;
import io.uqp.console.tenant.TrinoBackstopWriter.Target;
import io.uqp.console.validation.Validation;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongSupplier;

import static io.uqp.console.http.Router.Access.PLATFORM_ADMIN;

/**
 * Trino Engine 兜底 (LLD 8.3, platform admins only): the numbers of each Trino cluster's own resource groups
 * (uqp_trino_backstop: global with analytic, serving and other), written into Trino's resource-group database as the
 * cluster's fixed tree. Saving stores the numbers first and then writes the tree; when the write fails the numbers stay
 * saved, the page shows that Trino's tables differ, and 重新写入 retries. The console also writes every stored tree at
 * start. Each cluster's {@code environment} is the one its {@code GET /v1/info} reports, and no two clusters share one.
 */
public final class TrinoBackstopHandler
{
    static final String TARGET = "trino-backstop";
    private static final Logger log = LoggerFactory.getLogger(TrinoBackstopHandler.class);
    private static final long DEFAULT_SYNC_CACHE_TTL_NS = TimeUnit.SECONDS.toNanos(10);
    private static final int MAX_SYNC_CACHE_ENTRIES = 256;
    private static final int MAX_CONCURRENT_CHECKS = 2;

    private record SyncCacheKey(Cluster cluster, String backendUrl) {}

    private record CachedSync(long expiresAtNanos, TrinoBackstopWriter.Sync sync) {}

    private final Jdbi jdbi;
    private final AuditLog audit;
    private final TrinoBackstopWriter writer;
    private final Function<Cluster, TrinoBackstopWriter.Sync> syncChecker;
    private final long syncCacheTtlNanos;
    private final LongSupplier nanoClock;
    private final ConcurrentHashMap<SyncCacheKey, CachedSync> syncCache = new ConcurrentHashMap<>();
    private final Semaphore checkPermits = new Semaphore(MAX_CONCURRENT_CHECKS);

    public TrinoBackstopHandler(Jdbi jdbi, AuditLog audit, TrinoBackstopWriter writer)
    {
        this(jdbi, audit, writer, writer == null ? _ -> TrinoBackstopWriter.Sync.UNKNOWN : writer::check,
                DEFAULT_SYNC_CACHE_TTL_NS, System::nanoTime);
    }

    TrinoBackstopHandler(
            Jdbi jdbi,
            AuditLog audit,
            TrinoBackstopWriter writer,
            Function<Cluster, TrinoBackstopWriter.Sync> syncChecker,
            long syncCacheTtlNanos,
            LongSupplier nanoClock)
    {
        this.jdbi = jdbi;
        this.audit = audit;
        this.writer = writer;
        this.syncChecker = syncChecker;
        this.syncCacheTtlNanos = syncCacheTtlNanos;
        this.nanoClock = nanoClock;
    }

    public void register(Router router, Restorers restorers)
    {
        router.get("/api/v1/trino-backstop", PLATFORM_ADMIN, this::list)
                .get("/api/v1/trino-backstop/suggested", PLATFORM_ADMIN, req -> {
                    int memory = memoryMb(req.query("memoryMb"));
                    return Map.of("memoryMb", memory, "parts", TrinoBackstop.partsJson(TrinoBackstop.suggested(memory)));
                })
                .put("/api/v1/trino-backstop/{cluster}", PLATFORM_ADMIN, this::save)
                .delete("/api/v1/trino-backstop/{cluster}", PLATFORM_ADMIN, req -> jdbi.inTransaction(h -> delete(h, req.user(), req.path("cluster"))))
                .post("/api/v1/trino-backstop/{cluster}/apply", PLATFORM_ADMIN, req -> write(req.user(), req.path("cluster")))
                .get("/api/v1/trino-backstop/{cluster}/environment", PLATFORM_ADMIN, this::environment);
        restorers.registerPlatform(TARGET, Restorers.ALL_CHANGES, (h, user, cluster, value) -> {
            if (value == null) {
                if (TrinoBackstopWriter.stored(h, cluster).isPresent()) {
                    delete(h, user, cluster);
                }
                return;
            }
            store(h, user, cluster, TrinoBackstop.parseEnvironment(value.path("environment").asText("")), TrinoBackstop.parseParts(value.get("parts")), null);
            // The writer reads the numbers on its own connection, so it writes once they are committed.
            h.afterCommit(() -> {
                try {
                    writer.apply(cluster);
                }
                catch (RuntimeException e) {
                    log.warn("Restored backstop numbers of {} are saved but not written to Trino yet: {}", cluster, e.getMessage());
                }
            });
        });
    }

    private Object list(Request req)
    {
        record Loaded(List<Cluster> clusters, Map<String, Map<String, Object>> meta, Map<String, Map<String, Object>> backends) {}
        Loaded loaded = jdbi.withHandle(h -> {
            Map<String, Map<String, Object>> meta = new LinkedHashMap<>();
            h.createQuery("SELECT cluster, updated_by, updated_at FROM uqp_trino_backstop WHERE part = 'global'").mapToMap()
                    .forEach(r -> meta.put(String.valueOf(r.get("cluster")), r));
            return new Loaded(TrinoBackstopWriter.storedAll(h), meta, backends(h));
        });
        List<Map<String, Object>> clusters = new ArrayList<>();
        for (Cluster c : loaded.clusters()) {
            Map<String, Object> backend = loaded.backends().get(c.cluster());
            Map<String, Object> meta = loaded.meta().getOrDefault(c.cluster(), Map.of());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("cluster", c.cluster());
            m.put("environment", c.environment());
            m.put("registered", backend != null);
            m.put("routingGroup", backend == null ? null : backend.get("routing_group"));
            m.put("active", backend != null && Rows.bool(backend.get("active")));
            m.put("parts", TrinoBackstop.partsJson(c.parts()));
            String backendUrl = backend == null ? null : Rows.text(backend.get("backend_url"));
            m.put("sync", checkSync(c, backendUrl).name());
            m.put("updatedBy", meta.get("updated_by"));
            m.put("updatedAt", Rows.instant(meta.get("updated_at")));
            clusters.add(m);
        }
        List<Map<String, Object>> unset = new ArrayList<>();
        loaded.backends().forEach((name, b) -> {
            if (loaded.clusters().stream().noneMatch(c -> c.cluster().equals(name))) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("cluster", name);
                m.put("routingGroup", b.get("routing_group"));
                m.put("active", Rows.bool(b.get("active")));
                unset.add(m);
            }
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("clusters", clusters);
        out.put("unset", unset);
        out.put("parts", TrinoBackstop.partList());
        return out;
    }

    TrinoBackstopWriter.Sync checkSync(Cluster c, String backendUrl)
    {
        SyncCacheKey key = new SyncCacheKey(c, backendUrl);
        long now = nanoClock.getAsLong();
        CachedSync cached = syncCache.get(key);
        if (cached != null && now < cached.expiresAtNanos()) {
            return cached.sync();
        }
        boolean acquired = false;
        try {
            acquired = checkPermits.tryAcquire(2, TimeUnit.SECONDS);
            if (!acquired) {
                return TrinoBackstopWriter.Sync.UNKNOWN;
            }
            now = nanoClock.getAsLong();
            cached = syncCache.get(key);
            if (cached != null && now < cached.expiresAtNanos()) {
                return cached.sync();
            }
            TrinoBackstopWriter.Sync result = syncChecker.apply(c);
            putSyncCache(key, result);
            return result;
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return TrinoBackstopWriter.Sync.UNKNOWN;
        }
        finally {
            if (acquired) {
                checkPermits.release();
            }
        }
    }

    private void putSyncCache(SyncCacheKey key, TrinoBackstopWriter.Sync sync)
    {
        long now = nanoClock.getAsLong();
        if (syncCache.size() >= MAX_SYNC_CACHE_ENTRIES) {
            syncCache.entrySet().removeIf(e -> now >= e.getValue().expiresAtNanos());
            if (syncCache.size() >= MAX_SYNC_CACHE_ENTRIES) {
                syncCache.clear();
            }
        }
        syncCache.put(key, new CachedSync(now + syncCacheTtlNanos, sync));
    }

    void invalidateSyncCache(String cluster)
    {
        syncCache.keySet().removeIf(k -> k.cluster().cluster().equals(cluster));
    }

    private record ClusterParam(
            @NotBlank(message = "Trino Engine 名称不能为空")
            @Pattern(regexp = Validation.BACKEND_NAME_REGEX, message = "Trino Engine 名称以字母或数字开头，只能用字母、数字、下划线和短横线，最多 64 个字符")
            String cluster) {}

    private record EnvironmentBody(
            @NotBlank(message = "environment 不能为空")
            @Size(max = 128, message = "environment 最多 128 个字符")
            String environment) {}

    private Object save(Request req)
            throws IOException
    {
        String cluster = Validation.validate(new ClusterParam(req.path("cluster"))).cluster();
        JsonNode body = req.json();
        ConsoleUser user = req.user();
        user.requirePlatformAdmin("设置 Trino Engine 兜底");
        String environment = TrinoBackstop.parseEnvironment(Validation.bind(body, EnvironmentBody.class).environment());
        Map<Part, Numbers> parts = TrinoBackstop.parseParts(body.get("parts"));
        checkBackstopTree(cluster, environment, parts);
        // Read backend URL on a short handle and probe GET /v1/info completely outside the uqp_gateway write transaction.
        String url = jdbi.withHandle(h -> {
            checkEnvironmentAvailable(h, cluster, environment);
            return writer.requireRegisteredUrl(h, cluster);
        });
        Target target = writer.probe(cluster, url);
        target.requireEnvironment(environment);
        jdbi.useTransaction(h -> store(h, user, cluster, environment, parts, target, false));
        invalidateSyncCache(cluster);
        return write(user, cluster);
    }

    /**
     * Stores (and audits) one cluster's numbers; the tree is written afterwards. The environment must not belong to
     * another cluster, and Trino must be able to load the tree.
     */
    void store(Handle h, ConsoleUser user, String cluster, String environment, Map<Part, Numbers> parts, Target registration)
    {
        store(h, user, cluster, environment, parts, registration, registration != null);
    }

    void store(Handle h, ConsoleUser user, String cluster, String environment, Map<Part, Numbers> parts, Target preProbed, boolean registering)
    {
        user.requirePlatformAdmin("设置 Trino Engine 兜底");
        Cluster wanted = checkBackstopTree(cluster, environment, parts);
        checkEnvironmentAvailable(h, cluster, environment);
        Target target = preProbed != null ? preProbed : writer.registeredTarget(h, cluster);
        target.requireEnvironment(environment);
        TrinoBackstopWriter.checkBinding(h, target, registering);
        h.createQuery("SELECT part FROM uqp_trino_backstop WHERE cluster = :c ORDER BY part FOR UPDATE").bind("c", cluster).mapTo(String.class).list();
        Optional<Cluster> before = TrinoBackstopWriter.stored(h, cluster);
        for (Part p : Part.values()) {
            Numbers n = parts.get(p);
            var upsert = h.createUpdate("""
                            INSERT INTO uqp_trino_backstop (cluster, part, environment, max_concurrency, max_queued, memory_mb, weight, updated_by, updated_at)
                            VALUES (:c, :p, :e, :conc, :queued, :mem, :weight, :by, CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
                            ON CONFLICT (cluster, part) DO UPDATE SET environment = EXCLUDED.environment, max_concurrency = EXCLUDED.max_concurrency,
                              max_queued = EXCLUDED.max_queued, memory_mb = EXCLUDED.memory_mb, weight = EXCLUDED.weight,
                              updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at
                            """)
                    .bind("c", cluster)
                    .bind("p", p.id())
                    .bind("e", environment)
                    .bind("conc", n.maxConcurrency())
                    .bind("queued", n.maxQueued())
                    .bind("mem", n.memoryMb())
                    .bind("by", user.account());
            if (n.weight() == null) {
                upsert.bindNull("weight", Types.INTEGER);
            }
            else {
                upsert.bind("weight", n.weight());
            }
            upsert.execute();
        }
        audit.record(h, user.account(), before.isEmpty() ? "CREATE" : "UPDATE", TARGET, cluster,
                AuditLog.change(before.map(TrinoBackstopHandler::clusterJson).orElse(null), clusterJson(wanted)));
        invalidateSyncCache(cluster);
    }

    private static Cluster checkBackstopTree(String cluster, String environment, Map<Part, Numbers> parts)
    {
        Cluster wanted = new Cluster(cluster, environment, parts);
        List<String> problems = TrinoBackstop.problems(TrinoBackstop.tree(wanted));
        if (!problems.isEmpty()) {
            throw new ApiException(400, "BACKSTOP_INVALID", "这些数值写进 Trino 后 Trino 会读不了：" + String.join("；", problems), null, Map.of("problems", problems));
        }
        return wanted;
    }

    private static void checkEnvironmentAvailable(Handle h, String cluster, String environment)
    {
        Optional<String> other = h.createQuery("SELECT cluster FROM uqp_trino_backstop WHERE environment = :e AND cluster <> :c ORDER BY cluster LIMIT 1")
                .bind("e", environment)
                .bind("c", cluster)
                .mapTo(String.class)
                .findOne();
        if (other.isPresent()) {
            throw new ApiException(409, "ENVIRONMENT_TAKEN", "Trino Engine " + other.get() + " 已经用了 environment " + environment
                    + "。每个 Trino Engine 的 node.environment 要不一样，否则它们会共用一棵资源组树", "environment", Map.of("cluster", other.get()));
        }
    }

    /** Writes the stored numbers into Trino's tables; the numbers are already saved when this fails. */
    Map<String, Object> write(ConsoleUser user, String cluster)
    {
        return write(user, cluster, null);
    }

    Map<String, Object> write(ConsoleUser user, String cluster, String registrationUrl)
    {
        user.requirePlatformAdmin("写入 Trino Engine 兜底");
        TrinoBackstopWriter.Outcome outcome;
        try {
            outcome = registrationUrl == null ? writer.apply(cluster) : writer.applyBeforeRegistration(cluster, registrationUrl);
        }
        catch (ApiException e) {
            if ("NOT_FOUND".equals(e.code())) {
                throw e;
            }
            throw new ApiException(e.status(), "BACKSTOP_NOT_APPLIED", "数值已保存，但还没写进 Trino 资源组库：" + e.getMessage() + "。处理好后点「重新写入」",
                    null, Map.of("cause", e.code()));
        }
        catch (RuntimeException e) {
            log.error("Writing the Trino backstop of {} failed", cluster, e);
            throw new ApiException(502, "BACKSTOP_NOT_APPLIED", "数值已保存，但写 Trino 资源组库时出错（" + e.getClass().getSimpleName()
                    + "）。请稍后点「重新写入」；一直失败请查看控制台日志");
        }
        Map<String, Object> written = new LinkedHashMap<>();
        written.put("inserted", outcome.inserted());
        written.put("updated", outcome.updated());
        written.put("deleted", outcome.deleted());
        if (outcome.changed()) {
            try {
                jdbi.useHandle(h -> audit.record(h, user.account(), "APPLY", TARGET, cluster,
                        Map.of("environment", outcome.environment(), "written", written)));
            }
            catch (RuntimeException e) {
                log.error("Could not record the write of the Trino backstop of {} by {}", cluster, user.account(), e);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("cluster", cluster);
        out.put("environment", outcome.environment());
        out.put("written", written);
        invalidateSyncCache(cluster);
        return out;
    }

    /** Drops the stored numbers; the tree in Trino's database is left as it is (the cluster may still run). */
    Map<String, Object> delete(Handle h, ConsoleUser user, String cluster)
    {
        user.requirePlatformAdmin("删除 Trino Engine 兜底");
        h.createQuery("SELECT part FROM uqp_trino_backstop WHERE cluster = :c FOR UPDATE").bind("c", cluster).mapTo(String.class).list();
        Cluster before = TrinoBackstopWriter.stored(h, cluster)
                .orElseThrow(() -> ApiException.notFound("Trino Engine " + cluster + " 没有兜底数值"));
        h.createUpdate("DELETE FROM uqp_trino_backstop WHERE cluster = :c").bind("c", cluster).execute();
        audit.record(h, user.account(), "DELETE", TARGET, cluster, AuditLog.change(clusterJson(before), null));
        invalidateSyncCache(cluster);
        return Map.of("status", "ok", "cluster", cluster);
    }

    /**
     * The environment the cluster reports itself, so the page can fill it in, and the numbers of the tree already in
     * Trino's database for it (for example the one the deployment seeds), so they can be taken over as they are.
     */
    private Object environment(Request req)
    {
        String cluster = req.path("cluster");
        Target target = writer.registeredTarget(cluster);
        String environment = target.environment();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cluster", cluster);
        out.put("environment", environment);
        out.put("url", target.url());
        out.put("existing", writer.existing(environment).map(TrinoBackstop::partsJson).orElse(null));
        return out;
    }

    /** {@code node.environment} from the coordinator's {@code GET /v1/info}; 502 TRINO_UNREACHABLE when unreadable. */
    Target probe(String cluster, String url)
    {
        return writer.probe(cluster, url);
    }

    /** The numbers already in Trino's database for an environment, when that tree has the fixed shape. */
    Optional<Map<Part, Numbers>> existing(String environment)
    {
        return writer.existing(environment);
    }

    /** Registered Trino backends by name (trino-gateway's own table; empty before the gateway created it). */
    static Map<String, Map<String, Object>> backends(Handle h)
    {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (Sql.tableExists(h, "gateway_backend")) {
            h.createQuery("SELECT name, routing_group, backend_url, active FROM gateway_backend ORDER BY name").mapToMap()
                    .forEach(r -> out.put(String.valueOf(r.get("name")), r));
        }
        return out;
    }

    /** The cluster memory queries may use, in MB, for the suggested numbers. */
    static int memoryMb(String raw)
    {
        long value = -1;
        try {
            value = raw == null ? -1 : Long.parseLong(raw.trim());
        }
        catch (NumberFormatException e) {
            // reported below
        }
        if (value < 1 || value > TrinoBackstop.MAX_MEMORY_MB) {
            throw ApiException.invalid("memoryMb", "Trino Engine 能给查询用的内存要填 1 到 " + TrinoBackstop.MAX_MEMORY_MB + " 之间的整数（MB）");
        }
        return (int) value;
    }

    static Map<String, Object> clusterJson(Cluster c)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cluster", c.cluster());
        m.put("environment", c.environment());
        m.put("parts", TrinoBackstop.partsJson(c.parts()));
        return m;
    }
}
