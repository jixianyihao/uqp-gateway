package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.db.Rows;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Request;
import io.uqp.console.http.Router;
import io.uqp.console.tenant.Tenants;
import io.uqp.console.validation.Validation;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static io.uqp.console.http.Router.Access.ADMIN;

/**
 * 临时提额: raise a group's (or one account's) limits until a time; the gateway drops the raise by itself when it
 * expires, and 提前恢复 deletes it. A raise belongs to its group's tenant: a tenant admin works only on his tenants'.
 */
public final class QuotaOverrideHandler
{
    static final String TARGET = "quota-override";
    private static final long MIN_TTL_SECONDS = 60;
    private static final long MAX_TTL_SECONDS = 30L * 24 * 3600;
    private static final long DEFAULT_TTL_SECONDS = 3600;
    private static final Set<String> GROUP_FIELDS = Set.of("resourceGroup", "maxConcurrency", "maxConcurrencyPerAccount",
            "cpu1dSec", "cpu7dSec", "spark1dSec", "spark7dSec");
    private static final Set<String> TENANT_EXTRA_FIELDS = Set.of("tenant", "engine", "account", "extraConcurrency", "ttlSeconds", "reason");

    private record TenantExtraInput(
            @NotBlank @Size(max = 32) String tenant,
            @NotBlank @Pattern(regexp = "trino|spark", message = "请选择 trino 或 spark") String engine,
            @Size(max = 128) String account,
            @NotNull @Min(1) Integer extraConcurrency,
            @NotNull @Min(MIN_TTL_SECONDS) @Max(MAX_TTL_SECONDS) Long ttlSeconds,
            @NotBlank @Size(max = 255) String reason)
    {
        private TenantExtraInput
        {
            account = account == null || account.isBlank() ? null : account.strip();
        }
    }

    /** A null cap leaves the group's own value in force. */
    private record CreateInput(
            @NotBlank(message = "资源组不能为空")
            @Size(max = 64, message = "资源组最多 64 个字符")
            String resourceGroup,
            @Size(max = 128, message = "账号最多 128 个字符")
            String account,
            @Min(value = 0, message = "全组并发上限不能小于 0")
            Integer maxConcurrency,
            @Min(value = 0, message = "每个账号的并发上限不能小于 0")
            Integer maxConcurrencyPerAccount,
            @Min(value = 0, message = "今天的 Trino CPU 用量上限不能小于 0")
            Long cpu1dSec,
            @Min(value = 0, message = "近 7 天的 Trino CPU 用量上限不能小于 0")
            Long cpu7dSec,
            @Min(value = 0, message = "今天的 Spark 用量上限不能小于 0")
            Long spark1dSec,
            @Min(value = 0, message = "近 7 天的 Spark 用量上限不能小于 0")
            Long spark7dSec,
            @Min(value = MIN_TTL_SECONDS, message = "有效时长（秒）不能小于 " + MIN_TTL_SECONDS)
            @Max(value = MAX_TTL_SECONDS, message = "有效时长（秒）不能大于 " + MAX_TTL_SECONDS)
            Long ttlSeconds,
            @Size(max = 255, message = "原因最多 255 个字符")
            String reason)
    {
        boolean hasAnyCap()
        {
            return maxConcurrency != null || maxConcurrencyPerAccount != null
                    || cpu1dSec != null || cpu7dSec != null || spark1dSec != null || spark7dSec != null;
        }
    }

    private final Jdbi jdbi;
    private final AuditLog audit;

    public QuotaOverrideHandler(Jdbi jdbi, AuditLog audit)
    {
        this.jdbi = jdbi;
        this.audit = audit;
    }

    public void register(Router router, Restorers restorers)
    {
        router.get("/api/v1/quota-overrides", ADMIN, this::list)
                .post("/api/v1/quota-overrides", ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> Map.of("status", "ok", "id", create(h, req.user(), body)));
                })
                .delete("/api/v1/quota-overrides/{id}", ADMIN, req -> {
                    long id = overrideId(req.path("id"));
                    return jdbi.inTransaction(h -> {
                        end(h, req.user(), id);
                        return Map.of("status", "restored", "id", id);
                    });
                });
        // Undo a raise (end it early), or bring back one ended early while its time has not run out.
        restorers.register(TARGET, Set.of("CREATE", "DELETE"), this::restore);
    }

    /** {@code ?tenant=&includeExpired=}: the raises of the tenants the caller may see. */
    private Object list(Request req)
    {
        ConsoleUser user = req.user();
        String only = user.listFilter(req.query("tenant"));
        boolean includeExpired = "true".equalsIgnoreCase(req.query("includeExpired"));
        String since = includeExpired ? "(CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') - INTERVAL '7 days'" : "(CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')";
        return jdbi.withHandle(h -> Map.of("overrides", h.createQuery("""
                        SELECT o.*, o.expires_at > (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') AS active,
                               COALESCE(o.grant_tenant, g.tenant) AS owning_tenant
                        FROM uqp_quota_override o LEFT JOIN uqp_resource_group g ON g.name = o.resource_group
                        WHERE o.expires_at > %s ORDER BY o.id DESC
                        """.formatted(since))
                .mapToMap()
                .list()
                .stream()
                .filter(r -> user.canSee(Rows.text(r.get("owning_tenant"))) && (only == null || only.equals(Rows.text(r.get("owning_tenant")))))
                .map(r -> {
                    Map<String, Object> m = json(r);
                    m.put("tenant", Rows.text(r.get("owning_tenant")));
                    return m;
                })
                .toList()));
    }

    static Map<String, Object> json(Map<String, Object> row)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", Rows.longOrNull(row.get("id")));
        m.put("resourceGroup", row.get("resource_group"));
        m.put("account", Rows.text(row.get("account")));
        m.put("maxConcurrency", Rows.intOrNull(row.get("max_concurrency")));
        m.put("maxConcurrencyPerAccount", Rows.intOrNull(row.get("max_concurrency_per_account")));
        m.put("cpu1dSec", Rows.longOrNull(row.get("cpu_1d_sec")));
        m.put("cpu7dSec", Rows.longOrNull(row.get("cpu_7d_sec")));
        m.put("spark1dSec", Rows.longOrNull(row.get("spark_1d_sec")));
        m.put("spark7dSec", Rows.longOrNull(row.get("spark_7d_sec")));
        m.put("expiresAt", Rows.instant(row.get("expires_at")));
        m.put("reason", row.get("reason"));
        m.put("createdAt", Rows.instant(row.get("created_at")));
        m.put("active", Rows.bool(row.get("active")));
        if (row.get("extra_concurrency") != null) {
            m.put("tenant", row.get("grant_tenant"));
            m.put("engine", row.get("engine"));
            m.put("extraConcurrency", Rows.intOrNull(row.get("extra_concurrency")));
        }
        return m;
    }

    /** The tenant of the raise's group, which the caller must administer. */
    private static String tenantOf(Handle h, ConsoleUser user, String group)
    {
        String tenant = Tenants.tenantOfGroup(h, group).orElseThrow(() -> ApiException.invalid("resourceGroup", "资源组 " + group + " 不存在"));
        user.requireTenant(tenant);
        return tenant;
    }

    long create(Handle h, ConsoleUser user, JsonNode body)
    {
        if (body.hasNonNull("engine") || body.hasNonNull("extraConcurrency") || (body.hasNonNull("tenant") && !body.hasNonNull("resourceGroup"))) {
            user.requirePlatformAdmin("授予租户额外并发");
            if (GROUP_FIELDS.stream().anyMatch(body::hasNonNull)) {
                throw ApiException.invalid("resourceGroup", "租户额外并发和资源组提额必须分别申请");
            }
            TenantExtraInput grant = Validation.bind(body, TenantExtraInput.class);
            if (grant.account() == null) {
                for (var field : body.properties()) {
                    if (!field.getValue().isNull() && !TENANT_EXTRA_FIELDS.contains(field.getKey())) {
                        throw ApiException.invalid(field.getKey(), "共享提额中有无法识别的字段，请核对字段名");
                    }
                }
            }
            return saveTenantExtra(h, user, null, grant.tenant(), grant.engine(), grant.account(), grant.extraConcurrency(),
                    grant.ttlSeconds(), null, grant.reason());
        }
        CreateInput in = Validation.bind(body, CreateInput.class);
        if (!in.hasAnyCap()) {
            throw ApiException.invalid("maxConcurrency", "至少填一个要临时调整的上限");
        }
        long ttlSeconds = in.ttlSeconds() == null ? DEFAULT_TTL_SECONDS : in.ttlSeconds();
        String tenant = tenantOf(h, user, in.resourceGroup());
        if (!user.platformAdmin()) {
            enforceIntraTenantCeiling(h, tenant, in);
        }
        long id = h.createUpdate("""
                        INSERT INTO uqp_quota_override
                          (resource_group, account, max_concurrency, max_concurrency_per_account,
                           cpu_1d_sec, cpu_7d_sec, spark_1d_sec, spark_7d_sec, expires_at, reason, created_at)
                        VALUES (:rg, :account, :mc, :mca, :c1, :c7, :s1, :s7,
                                (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') + (:ttl * INTERVAL '1 second'), :reason, CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
                        """)
                .bind("rg", in.resourceGroup())
                .bind("account", in.account())
                .bind("mc", in.maxConcurrency())
                .bind("mca", in.maxConcurrencyPerAccount())
                .bind("c1", in.cpu1dSec())
                .bind("c7", in.cpu7dSec())
                .bind("s1", in.spark1dSec())
                .bind("s7", in.spark7dSec())
                .bind("ttl", ttlSeconds)
                .bind("reason", in.reason() == null ? "" : in.reason())
                .executeAndReturnGeneratedKeys("id")
                .mapTo(Long.class)
                .one();
        audit.recordFor(h, tenant, user.account(), "CREATE", TARGET, String.valueOf(id), AuditLog.change(null, json(load(h, id).orElseThrow())));
        return id;
    }

    /**
     * A tenant admin may redistribute quotas inside the tenant, never above the tenant's own allocated ceiling;
     * exceeding the tenant quota requires a platform-approved TENANT_EXTRA_CONCURRENCY request.
     */
    private static void enforceIntraTenantCeiling(Handle h, String tenant, CreateInput in)
    {
        Tenants.Tenant t = Tenants.find(h, tenant).orElseThrow(() -> ApiException.invalid("tenant", "租户 " + tenant + " 不存在"));
        int tenantMaxConc = Math.max(t.trinoQuota(), t.sparkQuota());
        if (in.maxConcurrency() != null && tenantMaxConc > 0 && in.maxConcurrency() > tenantMaxConc) {
            throw ApiException.invalid("maxConcurrency",
                    "租户内临时调额不能超过租户总并发配额（" + tenantMaxConc + "）；如需突破租户配额，请发起「临时提额审批申请」");
        }
        if (in.maxConcurrencyPerAccount() != null && in.maxConcurrency() != null && in.maxConcurrencyPerAccount() > in.maxConcurrency()) {
            throw ApiException.invalid("maxConcurrencyPerAccount", "单账号并发上限不能超过全组并发上限");
        }
        if (in.maxConcurrencyPerAccount() != null && tenantMaxConc > 0 && in.maxConcurrencyPerAccount() > tenantMaxConc) {
            throw ApiException.invalid("maxConcurrencyPerAccount",
                    "单账号并发上限不能超过租户总并发配额（" + tenantMaxConc + "）；如需突破配额请发起审批申请");
        }
        Optional<String> defName = Tenants.defaultGroup(h, tenant);
        if (defName.isPresent()) {
            h.createQuery("SELECT * FROM uqp_resource_group WHERE name = :n")
                    .bind("n", defName.get())
                    .mapToMap()
                    .findOne()
                    .ifPresent(row -> {
                        checkUsageCeiling("cpu1dSec", in.cpu1dSec(), Rows.longOrNull(row.get("cpu_1d_sec")), "当日 Trino CPU 上限");
                        checkUsageCeiling("cpu7dSec", in.cpu7dSec(), Rows.longOrNull(row.get("cpu_7d_sec")), "近 7 天 Trino CPU 上限");
                        checkUsageCeiling("spark1dSec", in.spark1dSec(), Rows.longOrNull(row.get("spark_1d_sec")), "当日 Spark 用量上限");
                        checkUsageCeiling("spark7dSec", in.spark7dSec(), Rows.longOrNull(row.get("spark_7d_sec")), "近 7 天 Spark 用量上限");
                    });
        }
    }

    private static void checkUsageCeiling(String field, Long requested, Long ceiling, String label)
    {
        if (requested != null && ceiling != null && ceiling > 0 && requested > ceiling) {
            throw ApiException.invalid(field, label + "不能超过租户默认上限（" + ceiling + " 秒）；如需提升请提交配额审批申请");
        }
    }

    /** 提前恢复: deletes the raise, so the group's own limits apply again at the gateways' next reload. */
    void end(Handle h, ConsoleUser user, long id)
    {
        Map<String, Object> current = load(h, id).orElseThrow(() -> ApiException.notFound("没有这个临时提额，可能已经恢复过了"));
        String tenant;
        if (current.get("extra_concurrency") != null) {
            user.requirePlatformAdmin("撤销租户额外并发");
            tenant = Rows.text(current.get("grant_tenant"));
        }
        else {
            tenant = tenantOf(h, user, Objects.toString(current.get("resource_group"), ""));
        }
        h.createUpdate("DELETE FROM uqp_quota_override WHERE id = :id").bind("id", id).execute();
        audit.recordFor(h, tenant, user.account(), "DELETE", TARGET, String.valueOf(id), AuditLog.change(json(current), null));
    }

    /** Undoing a raise ends it; undoing an early end brings the raise back, with its id, until its original expiry. */
    void restore(Handle h, ConsoleUser user, String targetId, JsonNode value)
    {
        long id = overrideId(targetId);
        if (value != null && value.hasNonNull("extraConcurrency")) {
            user.requirePlatformAdmin("恢复租户额外并发");
            Instant expiry = parseInstant(value.path("expiresAt").asText(""));
            if (expiry == null) {
                throw ApiException.conflict("NOT_RESTORABLE", "授权记录缺少到期时间，不能恢复");
            }
            saveTenantExtra(h, user, id, value.path("tenant").asText(), value.path("engine").asText(), text(value, "account"),
                    value.path("extraConcurrency").intValue(), 0L, expiry, value.path("reason").asText());
            return;
        }
        Optional<Map<String, Object>> current = load(h, id);
        if (value == null) {
            if (current.isPresent()) {
                end(h, user, id);
            }
            return;
        }
        if (current.isPresent()) {
            return;
        }
        Instant expiresAt = parseInstant(value.path("expiresAt").asText(""));
        if (expiresAt == null || !expiresAt.isAfter(Instant.now())) {
            throw ApiException.conflict("NOT_RESTORABLE", "临时提额 " + id + " 本来的到期时间已经过了，恢复也不会再生效；需要的话请新建一个");
        }
        String group = value.path("resourceGroup").asText("");
        String tenant = tenantOf(h, user, group);
        h.createUpdate("""
                        INSERT INTO uqp_quota_override
                          (id, resource_group, account, max_concurrency, max_concurrency_per_account,
                           cpu_1d_sec, cpu_7d_sec, spark_1d_sec, spark_7d_sec, expires_at, reason, created_at)
                        VALUES (:id, :rg, :account, :mc, :mca, :c1, :c7, :s1, :s7, :exp, :reason, CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
                        """)
                .bind("id", id)
                .bind("rg", group)
                .bind("account", text(value, "account"))
                .bind("mc", value.hasNonNull("maxConcurrency") ? value.get("maxConcurrency").asInt() : null)
                .bind("mca", value.hasNonNull("maxConcurrencyPerAccount") ? value.get("maxConcurrencyPerAccount").asInt() : null)
                .bind("c1", value.hasNonNull("cpu1dSec") ? value.get("cpu1dSec").asLong() : null)
                .bind("c7", value.hasNonNull("cpu7dSec") ? value.get("cpu7dSec").asLong() : null)
                .bind("s1", value.hasNonNull("spark1dSec") ? value.get("spark1dSec").asLong() : null)
                .bind("s7", value.hasNonNull("spark7dSec") ? value.get("spark7dSec").asLong() : null)
                .bind("exp", LocalDateTime.ofInstant(expiresAt, ZoneOffset.UTC))
                .bind("reason", Objects.toString(text(value, "reason"), ""))
                .execute();
        audit.recordFor(h, tenant, user.account(), "CREATE", TARGET, String.valueOf(id), AuditLog.change(null, json(load(h, id).orElseThrow())));
    }

    private long saveTenantExtra(Handle h, ConsoleUser user, Long restoredId, String tenant, String engine, String account,
            int extra, long ttlSeconds, Instant expiry, String reason)
    {
        // Serializes admin writes across Console replicas, including a first grant and a concurrent tenant deletion.
        if (!Tenants.lock(h, tenant)) {
            throw ApiException.invalid("tenant", "租户 " + tenant + " 不存在");
        }
        LocalDateTime now = h.createQuery("SELECT clock_timestamp() AT TIME ZONE 'UTC'").mapTo(LocalDateTime.class).one();
        LocalDateTime until = expiry == null ? now.plusSeconds(ttlSeconds) : LocalDateTime.ofInstant(expiry, ZoneOffset.UTC);
        if (!until.isAfter(now)) {
            throw ApiException.conflict("NOT_RESTORABLE", "该授权已经到期，如有需要请新建授权");
        }
        if (restoredId != null && load(h, restoredId).isPresent()) {
            return restoredId;
        }
        boolean overlaps = h.createQuery("""
                        SELECT EXISTS(SELECT 1 FROM uqp_quota_override WHERE extra_concurrency IS NOT NULL
                          AND grant_tenant = :tenant AND engine = :engine
                          AND account IS NOT DISTINCT FROM :account AND expires_at > :now)
                        """)
                .bind("tenant", tenant).bind("engine", engine).bind("account", account).bind("now", now).mapTo(Boolean.class).one();
        if (overlaps) {
            throw ApiException.conflict("ACTIVE_TENANT_EXTRA", (account == null ? "此租户及引擎已有有效的共享授权" : "该账号在此租户及引擎上已有有效授权")
                    + "，请先撤销或等待到期");
        }
        h.createUpdate("INSERT INTO uqp_tenant_quota_protection (tenant, engine) VALUES (:tenant, :engine) ON CONFLICT DO NOTHING")
                .bind("tenant", tenant).bind("engine", engine).execute();
        var insert = h.createUpdate("""
                        INSERT INTO uqp_quota_override (id, grant_tenant, engine, account, extra_concurrency, expires_at, reason)
                        VALUES (%s, :tenant, :engine, :account, :extra, :expires, :reason)
                        """.formatted(restoredId == null ? "DEFAULT" : ":id"))
                .bind("tenant", tenant).bind("engine", engine).bind("account", account).bind("extra", extra)
                .bind("expires", until).bind("reason", reason);
        if (restoredId != null) {
            insert.bind("id", restoredId);
        }
        long id = insert.executeAndReturnGeneratedKeys("id").mapTo(Long.class).one();
        audit.recordFor(h, tenant, user.account(), "CREATE", TARGET, String.valueOf(id), AuditLog.change(null, json(load(h, id).orElseThrow())));
        return id;
    }

    private static Optional<Map<String, Object>> load(Handle h, long id)
    {
        return h.createQuery("SELECT *, expires_at > (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') AS active FROM uqp_quota_override WHERE id = :id FOR UPDATE")
                .bind("id", id)
                .mapToMap()
                .findOne();
    }

    private static long overrideId(String raw)
    {
        try {
            return Long.parseLong(raw);
        }
        catch (NumberFormatException e) {
            throw ApiException.notFound("没有这个临时提额");
        }
    }

    private static Instant parseInstant(String text)
    {
        try {
            return Instant.parse(text);
        }
        catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String text(JsonNode value, String field)
    {
        return value.hasNonNull(field) ? value.get(field).asText() : null;
    }
}
