package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.db.Rows;
import io.uqp.console.db.Sql;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Request;
import io.uqp.console.http.Router;
import io.uqp.console.policy.ResourceGroup;
import io.uqp.console.policy.ResourceGroupMatcher;
import io.uqp.console.tenant.Tenants;
import io.uqp.console.validation.Validation;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static io.uqp.console.http.Router.Access.ADMIN;
import static io.uqp.console.http.Router.Access.PLATFORM_ADMIN;

/**
 * 资源组: list, create, update, delete, move to another tenant, and the limits one account actually gets after
 * temporary raises. Every group belongs to one tenant: a tenant admin works only on his tenants' groups, and a group's
 * Trino forwarding group and Spark pool must be on its tenant's allow-list (LLD 11.1).
 */
public final class ResourceGroupHandler
{
    static final String TARGET = "resource-group";
    private static final String TABLE = "uqp_resource_group";

    private interface CreateCheck {}

    private record KeyInput(
            @NotBlank(message = "名称不能为空")
            @Size(max = 64, message = "名称最多 64 个字符")
            @Pattern(regexp = Validation.RESOURCE_GROUP_NAME_REGEX, groups = CreateCheck.class, message = "名称只能用小写字母、数字和下划线，2 到 64 个字符")
            String name,
            @Size(max = 32, message = "租户最多 32 个字符")
            String tenant) {}

    private record MoveInput(
            @NotBlank(message = "目标租户不能为空")
            @Size(max = 32, message = "目标租户最多 32 个字符")
            String tenant) {}

    private record GroupInput(
            @NotNull(message = "设为默认要填 true 或 false")
            Boolean isDefault,
            @Min(value = 0, message = "全组并发上限不能小于 0")
            Integer maxConcurrency,
            @Min(value = 0, message = "每个账号的并发上限不能小于 0")
            Integer maxConcurrencyPerAccount,
            @Min(value = 0, message = "全组今天的 Trino CPU 用量上限不能小于 0")
            Long cpu1dSec,
            @Min(value = 0, message = "全组近 7 天的 Trino CPU 用量上限不能小于 0")
            Long cpu7dSec,
            @Min(value = 0, message = "每个账号今天的 Trino CPU 用量上限不能小于 0")
            Long accountCpu1dSec,
            @Min(value = 0, message = "每个账号近 7 天的 Trino CPU 用量上限不能小于 0")
            Long accountCpu7dSec,
            @Min(value = 0, message = "全组今天的 Spark 用量上限不能小于 0")
            Long spark1dSec,
            @Min(value = 0, message = "全组近 7 天的 Spark 用量上限不能小于 0")
            Long spark7dSec,
            @Min(value = 0, message = "每个账号今天的 Spark 用量上限不能小于 0")
            Long accountSpark1dSec,
            @Min(value = 0, message = "每个账号近 7 天的 Spark 用量上限不能小于 0")
            Long accountSpark7dSec,
            @Min(value = 1, message = "单个 Trino 查询的最长运行时间不能小于 1")
            Integer trinoMaxRunTimeSec,
            @Min(value = 1, message = "单个 Trino 查询的 CPU 时间上限不能小于 1")
            Integer trinoMaxCpuTimeSec,
            @Min(value = 1, message = "单个 Trino 查询的扫描量上限不能小于 1")
            Long trinoMaxScanBytes,
            @Min(value = 1, message = "单个 Trino 查询的内存上限不能小于 1")
            Long trinoMaxMemoryBytes,
            @Min(value = 1, message = "单个 Spark 查询的最长运行时间不能小于 1")
            Integer sparkMaxRunTimeSec,
            @Size(max = 64, message = "Trino 转发组最多 64 个字符")
            String trinoGroup,
            @Size(max = 64, message = "Spark 池最多 64 个字符")
            String sparkPool)
    {
        Map<String, Object> toRow(String name, String tenant)
        {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", name);
            row.put("tenant", tenant);
            row.put("is_default", Boolean.TRUE.equals(isDefault) ? 1 : 0);
            row.put("max_concurrency", maxConcurrency == null ? 0 : maxConcurrency);
            row.put("max_concurrency_per_account", maxConcurrencyPerAccount == null ? 0 : maxConcurrencyPerAccount);
            row.put("cpu_1d_sec", cpu1dSec);
            row.put("cpu_7d_sec", cpu7dSec);
            row.put("account_cpu_1d_sec", accountCpu1dSec);
            row.put("account_cpu_7d_sec", accountCpu7dSec);
            row.put("spark_1d_sec", spark1dSec);
            row.put("spark_7d_sec", spark7dSec);
            row.put("account_spark_1d_sec", accountSpark1dSec);
            row.put("account_spark_7d_sec", accountSpark7dSec);
            row.put("trino_max_run_time_sec", trinoMaxRunTimeSec);
            row.put("trino_max_cpu_time_sec", trinoMaxCpuTimeSec);
            row.put("trino_max_scan_bytes", trinoMaxScanBytes);
            row.put("trino_max_memory_bytes", trinoMaxMemoryBytes);
            row.put("spark_max_run_time_sec", sparkMaxRunTimeSec);
            row.put("trino_group", trinoGroup);
            row.put("spark_pool", sparkPool);
            return row;
        }
    }

    private final Jdbi jdbi;
    private final AuditLog audit;

    public ResourceGroupHandler(Jdbi jdbi, AuditLog audit)
    {
        this.jdbi = jdbi;
        this.audit = audit;
    }

    public void register(Router router, Restorers restorers)
    {
        router.get("/api/v1/resource-groups", ADMIN, this::list)
                .post("/api/v1/resource-groups", ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> ok(create(h, req.user(), body, false)));
                })
                .put("/api/v1/resource-groups", ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> ok(update(h, req.user(), body)));
                })
                .delete("/api/v1/resource-groups/{name}", ADMIN, req -> jdbi.inTransaction(h -> {
                    delete(h, req.user(), req.path("name"));
                    return Map.of("status", "ok", "name", req.path("name"));
                }))
                .post("/api/v1/resource-groups/{name}/move", PLATFORM_ADMIN, this::move)
                .get("/api/v1/resource-groups/{name}/effective", ADMIN, this::effective);
        restorers.register(TARGET, Restorers.ALL_CHANGES, this::restore);
    }

    private static Map<String, Object> ok(Map<String, Object> row)
    {
        return Map.of("status", "ok", "name", row.get("name"), "tenant", row.get("tenant"));
    }

    /** {@code ?tenant=}: the groups the caller may see, or one tenant's. */
    private Object list(Request req)
    {
        ConsoleUser user = req.user();
        String tenant = user.listFilter(req.query("tenant"));
        return jdbi.withHandle(h -> Map.of("resourceGroups", Governance.groups(h).values().stream()
                .filter(g -> user.canSee(g.tenant()) && (tenant == null || tenant.equals(g.tenant())))
                .map(Governance::groupJson)
                .toList()));
    }

    /**
     * Defaults for a new group. There is no default Trino forwarding group: the gateway rejects Trino queries of a group
     * without one, so it must be chosen. Without a Spark pool the group's Spark queries are rejected the same way.
     */
    static Map<String, Object> defaults()
    {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("is_default", 0);
        row.put("max_concurrency", 10);
        row.put("max_concurrency_per_account", 3);
        row.put("cpu_1d_sec", null);
        row.put("cpu_7d_sec", null);
        row.put("account_cpu_1d_sec", null);
        row.put("account_cpu_7d_sec", null);
        row.put("spark_1d_sec", null);
        row.put("spark_7d_sec", null);
        row.put("account_spark_1d_sec", null);
        row.put("account_spark_7d_sec", null);
        row.put("trino_max_run_time_sec", null);
        row.put("trino_max_cpu_time_sec", null);
        row.put("trino_max_scan_bytes", null);
        row.put("trino_max_memory_bytes", null);
        row.put("spark_max_run_time_sec", null);
        row.put("trino_group", null);
        row.put("spark_pool", null);
        return row;
    }

    /**
     * Creates a group in the tenant the body names (409 when the name is taken in any tenant; the answer never says
     * where). The first group of a tenant becomes its default.
     *
     * @param makeDefault true for the default group made together with a new tenant
     */
    Map<String, Object> create(Handle h, ConsoleUser user, JsonNode body, boolean makeDefault)
    {
        KeyInput key = Validation.bind(body, KeyInput.class, jakarta.validation.groups.Default.class, CreateCheck.class);
        String name = key.name();
        String tenant = user.tenantForCreate(key.tenant());
        if (!Tenants.lock(h, tenant)) {
            throw ApiException.invalid("tenant", "租户 " + tenant + " 不存在");
        }
        if (h.createQuery("SELECT 1 FROM uqp_resource_group WHERE name = :name FOR UPDATE").bind("name", name).mapTo(Integer.class).findOne().isPresent()) {
            throw new ApiException(409, "NAME_TAKEN", "资源组名称 " + name + " 已被占用（全平台唯一），请换一个", "name", Map.of());
        }
        GroupInput in = Validation.merge(body, Governance.groupJson(Governance.group(defaults())), GroupInput.class);
        Map<String, Object> row = in.toRow(name, tenant);
        if (makeDefault || Tenants.defaultGroup(h, tenant).isEmpty()) {
            row.put("is_default", 1);
        }
        check(h, tenant, row, null);
        Sql.insert(h, TABLE, row);
        if (Rows.intOr(row.get("is_default"), 0) == 1) {
            clearOtherDefaults(h, tenant, name);
        }
        audit.recordFor(h, tenant, user.account(), "CREATE", TARGET, name, AuditLog.change(null, Governance.groupJson(Governance.group(row))));
        return row;
    }

    /** Updates a group in the tenant it belongs to now (404 when it does not exist). */
    Map<String, Object> update(Handle h, ConsoleUser user, JsonNode body)
    {
        KeyInput key = Validation.bind(body, KeyInput.class);
        String name = key.name();
        Map<String, Object> current = load(h, name);
        String tenant = Rows.text(current.get("tenant"));
        user.requireStored(tenant, key.tenant());
        GroupInput in = Validation.merge(body, Governance.groupJson(Governance.group(current)), GroupInput.class);
        Map<String, Object> row = in.toRow(name, tenant);
        boolean wasDefault = Rows.intOr(current.get("is_default"), 0) == 1;
        boolean nowDefault = Rows.intOr(row.get("is_default"), 0) == 1;
        if (wasDefault && !user.platformAdmin()) {
            throw ApiException.forbidden("PLATFORM_ADMIN_ONLY", "租户默认资源组配额仅平台管理员可修改；如需调整，请在「我的资源」提交配额申请");
        }
        if (!wasDefault && nowDefault && !user.platformAdmin()) {
            throw ApiException.forbidden("PLATFORM_ADMIN_ONLY", "切换默认资源组仅平台管理员可操作");
        }
        if (wasDefault && !nowDefault) {
            throw ApiException.invalid("isDefault", "不能直接取消默认资源组：把本租户的另一个资源组设为默认后，这个组会自动取消默认");
        }
        check(h, tenant, row, current);
        Sql.update(h, TABLE, row, Set.of("name"));
        if (nowDefault) {
            clearOtherDefaults(h, tenant, name);
        }
        audit.recordFor(h, tenant, user.account(), "UPDATE", TARGET, name,
                AuditLog.change(Governance.groupJson(Governance.group(current)), Governance.groupJson(Governance.group(row))));
        return row;
    }

    /** A tenant has exactly one default group: making one default clears the mark on the tenant's others. */
    private static void clearOtherDefaults(Handle h, String tenant, String name)
    {
        h.createUpdate("UPDATE uqp_resource_group SET is_default = 0 WHERE tenant = :t AND name <> :name AND is_default <> 0")
                .bind("t", tenant)
                .bind("name", name)
                .execute();
    }

    /**
     * The Trino forwarding group is required and, when it is set or changed, must have a Trino backend (trino-gateway's
     * {@code gateway_backend}; not checked before the gateway has created it). Both it and the Spark pool must be on the
     * tenant's allow-list.
     *
     * @param current the stored row, or null on create
     */
    static void check(Handle h, String tenant, Map<String, Object> row, Map<String, Object> current)
    {
        Object trinoGroup = row.get("trino_group");
        checkTrinoGroup(h, trinoGroup, current == null || !Objects.equals(trinoGroup, Rows.text(current.get("trino_group"))));
        Tenants.requireAllowed(h, tenant, Tenants.TRINO, trinoGroup.toString(), "trinoGroup");
        Object sparkPool = row.get("spark_pool");
        if (sparkPool != null) {
            if (!Governance.exists(h, "uqp_spark_pool", "name", sparkPool)) {
                throw ApiException.invalid("sparkPool", "Spark 池 " + sparkPool + " 不存在，请平台管理员先在「保护上限」里添加这个池");
            }
            Tenants.requireAllowed(h, tenant, Tenants.SPARK, sparkPool.toString(), "sparkPool");
        }
    }

    static void checkTrinoGroup(Handle h, Object trinoGroup, boolean changed)
    {
        if (trinoGroup == null) {
            throw ApiException.invalid("trinoGroup", "请选 Trino 转发组：资源组的 Trino 查询发到这里，不选的话这些查询会被网关拒绝");
        }
        String group = trinoGroup.toString();
        if (!Validation.ROUTING_GROUP.matcher(group).matches()) {
            throw ApiException.invalid("trinoGroup", "Trino 转发组只能用字母、数字、点、下划线和短横线，最多 64 个字符");
        }
        if (changed && Sql.tableExists(h, "gateway_backend")
                && !Governance.exists(h, "gateway_backend", "routing_group", group)) {
            throw ApiException.invalid("trinoGroup", "Trino 转发组 " + group + " 里还没有 Trino 后端，请先在「Trino 转发组」页面添加后端，或换一个转发组");
        }
    }

    /**
     * Deletes a group of a tenant the caller administers. A tenant's default group stays as long as the tenant does;
     * a group that rules or unexpired raises point to stays too.
     */
    void delete(Handle h, ConsoleUser user, String name)
    {
        Map<String, Object> current = load(h, name);
        String tenant = Rows.text(current.get("tenant"));
        user.requireTenant(tenant);
        List<String> reasons = new ArrayList<>();
        boolean isDefault = Rows.intOr(current.get("is_default"), 0) == 1;
        if (isDefault) {
            reasons.add("它是租户 " + tenant + " 的默认资源组，没命中分组规则的查询都会进它；租户在时它不能删，要换默认组，先把本租户另一个资源组设为默认");
        }
        List<Long> ruleIds = h.createQuery("SELECT id FROM uqp_rg_rule WHERE resource_group = :name ORDER BY priority, id")
                .bind("name", name)
                .mapTo(Long.class)
                .list();
        if (!ruleIds.isEmpty()) {
            reasons.add(ruleIds.size() + " 条分组规则指向它（规则编号 " + ruleIds.stream().map(String::valueOf).collect(Collectors.joining("、")) + "）");
        }
        List<Long> overrideIds = h.createQuery("SELECT id FROM uqp_quota_override WHERE resource_group = :name AND expires_at > (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') ORDER BY id")
                .bind("name", name)
                .mapTo(Long.class)
                .list();
        if (!overrideIds.isEmpty()) {
            reasons.add(overrideIds.size() + " 个临时提额还没到期");
        }
        if (!reasons.isEmpty()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("isDefault", isDefault);
            details.put("ruleIds", ruleIds);
            details.put("activeOverrideIds", overrideIds);
            throw new ApiException(409, "IN_USE", "资源组 " + name + " 还在用：" + String.join("；", reasons) + "。先处理这些再删除", null, details);
        }
        h.createUpdate("DELETE FROM uqp_resource_group WHERE name = :name").bind("name", name).execute();
        audit.recordFor(h, tenant, user.account(), "DELETE", TARGET, name, AuditLog.change(Governance.groupJson(Governance.group(current)), null));
    }

    /** {@code POST .../{name}/move {tenant}}: platform admins move a group, with its rules, to another tenant. */
    private Object move(Request req)
            throws IOException
    {
        String name = req.path("name");
        String to = Validation.bind(req.json(), MoveInput.class).tenant();
        return jdbi.inTransaction(h -> {
            Map<String, Object> row = moveTo(h, req.user(), name, to);
            return Map.of("status", "ok", "name", name, "tenant", row.get("tenant"));
        });
    }

    /**
     * Moves a group to another tenant. The tenant's default group stays; the group's forwarding group and pool must be
     * on the new tenant's allow-list, and its rules' priorities must be free there. Rules follow the group (a rule
     * belongs to the tenant of its group); raises, tokens and counted usage are untouched.
     */
    Map<String, Object> moveTo(Handle h, ConsoleUser user, String name, String to)
    {
        user.requirePlatformAdmin("把资源组迁到别的租户");
        Map<String, Object> current = load(h, name);
        String from = Rows.text(current.get("tenant"));
        if (to.equals(from)) {
            return current;
        }
        if (!Tenants.lock(h, to)) {
            throw ApiException.invalid("tenant", "租户 " + to + " 不存在");
        }
        if (Rows.intOr(current.get("is_default"), 0) == 1) {
            throw ApiException.conflict("DEFAULT_GROUP", "资源组 " + name + " 是租户 " + from + " 的默认资源组，租户在时不能迁走；先把租户 " + from + " 的另一个资源组设为默认");
        }
        String trino = Rows.text(current.get("trino_group"));
        if (trino != null && !Tenants.isAllowed(h, to, Tenants.TRINO, trino)) {
            throw ApiException.invalid("tenant", "租户 " + to + " 的允许清单里没有 Trino 转发组 " + trino + "，先把它加进清单，或先把资源组改到清单里有的转发组");
        }
        String spark = Rows.text(current.get("spark_pool"));
        if (spark != null && !Tenants.isAllowed(h, to, Tenants.SPARK, spark)) {
            throw ApiException.invalid("tenant", "租户 " + to + " 的允许清单里没有 Spark 池 " + spark + "，先把它加进清单，或先把资源组改到清单里有的池");
        }
        List<Integer> clashes = h.createQuery("""
                        SELECT r.priority FROM uqp_rg_rule r
                        WHERE r.resource_group = :name AND r.priority IN (
                          SELECT o.priority FROM uqp_rg_rule o JOIN uqp_resource_group g ON g.name = o.resource_group
                          WHERE g.tenant = :to)
                        ORDER BY r.priority
                        """)
                .bind("name", name)
                .bind("to", to)
                .mapTo(Integer.class)
                .list();
        if (!clashes.isEmpty()) {
            throw new ApiException(409, "PRIORITY_TAKEN", "资源组 " + name + " 的分组规则用的优先级 "
                    + clashes.stream().map(String::valueOf).collect(Collectors.joining("、")) + " 在租户 " + to
                    + " 已经有规则用了；先把这些规则的优先级改成别的数字，再迁移", null, Map.of("priorities", clashes));
        }
        h.createUpdate("UPDATE uqp_resource_group SET tenant = :to WHERE name = :name").bind("to", to).bind("name", name).execute();
        Map<String, Object> after = new LinkedHashMap<>(current);
        after.put("tenant", to);
        audit.recordFor(h, to, user.account(), "UPDATE", TARGET, name,
                AuditLog.change(Governance.groupJson(Governance.group(current)), Governance.groupJson(Governance.group(after))));
        return after;
    }

    /** Puts a group back to an earlier value through the normal save path (a value in another tenant moves it back). */
    void restore(Handle h, ConsoleUser user, String name, JsonNode value)
    {
        Optional<Map<String, Object>> current = find(h, name, true);
        if (value == null) {
            if (current.isPresent()) {
                delete(h, user, name);
            }
            return;
        }
        ObjectNode body = value.deepCopy();
        body.put("name", name);
        if (current.isEmpty()) {
            create(h, user, body, false);
            return;
        }
        String tenant = Rows.text(current.get().get("tenant"));
        String wanted = body.path("tenant").asText(tenant);
        if (!wanted.equals(tenant)) {
            moveTo(h, user, name, wanted);
        }
        update(h, user, body);
    }

    private Object effective(Request req)
    {
        String name = req.path("name");
        String account = req.query("account");
        ConsoleUser user = req.user();
        return jdbi.withHandle(h -> {
            ResourceGroup base = Governance.groups(h).get(name);
            if (base == null) {
                throw ApiException.notFound("资源组 " + name + " 不存在");
            }
            user.requireTenant(base.tenant());
            ResourceGroupMatcher.Applied applied = ResourceGroupMatcher.applyOverrides(base, Governance.activeOverrides(h), account, Instant.now());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("resourceGroup", name);
            out.put("tenant", base.tenant());
            out.put("account", account);
            out.put("overridesApplied", applied.overrideIds());
            out.put("limits", Governance.groupJson(applied.effective()));
            return out;
        });
    }

    private static Map<String, Object> load(Handle h, String name)
    {
        return find(h, name, true).orElseThrow(() -> ApiException.notFound("资源组 " + name + " 不存在"));
    }

    private static Optional<Map<String, Object>> find(Handle h, String name, boolean forUpdate)
    {
        return h.createQuery("SELECT * FROM uqp_resource_group WHERE name = :name" + (forUpdate ? " FOR UPDATE" : ""))
                .bind("name", name)
                .mapToMap()
                .findOne();
    }

    /** Lets other handlers check a group before pointing at it. */
    static boolean exists(Handle h, String name)
    {
        return Governance.exists(h, TABLE, "name", name);
    }
}
