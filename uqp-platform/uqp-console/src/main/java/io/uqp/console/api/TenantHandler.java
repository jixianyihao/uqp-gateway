package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.clients.EnterpriseDirectory;
import io.uqp.console.db.Rows;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import io.uqp.console.http.Request;
import io.uqp.console.http.Router;
import io.uqp.console.tenant.TenantResolver;
import io.uqp.console.tenant.Tenants;
import io.uqp.console.tenant.Tenants.Tenant;
import io.uqp.console.validation.OneOf;
import io.uqp.console.validation.Validation;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import static io.uqp.console.http.Router.Access.ADMIN;
import static io.uqp.console.http.Router.Access.PLATFORM_ADMIN;

/**
 * 租户 (LLD 11.1, 11.3): tenants with their quotas, allow-list and admins, and their members (departments and people).
 * Platform admins create, change and delete them; a tenant admin reads the tenants he administers. A tenant is created
 * in one save together with its default resource group, and deleted only when no member or service account points at
 * it any more, together with its rules, resource groups, allow-list and admins. Every write is in the change log.
 */
public final class TenantHandler
{
    static final String TARGET = "tenant";
    static final String MEMBER_TARGET = "tenant-member";
    static final String MEMBER_VALUE_REGEX = "^\\S{1,128}$";
    /** Accounts and department ids: no blanks, at most 128 characters. */
    static final Pattern MEMBER_VALUE = Pattern.compile(MEMBER_VALUE_REGEX);
    static final Set<String> MEMBER_KINDS = Set.of("DEPT", "PERSON");

    private record TenantIdInput(
            @NotBlank(message = "租户编号不能为空")
            @Size(max = 32, message = "租户编号最多 32 个字符")
            @jakarta.validation.constraints.Pattern(
                    regexp = Tenants.ID_REGEX,
                    message = "租户编号以小写字母开头，只能用小写字母、数字和下划线，2 到 32 个字符；它会写进 Redis 键和审计记录，建好后不能改")
            String id) {}

    private record TenantBodyInput(
            @NotBlank(message = "名称不能为空")
            @Size(max = 128, message = "名称最多 128 个字符")
            String name,
            @NotNull(message = "Trino 配额（最多同时跑几个查询）不能为空")
            @Min(value = 0, message = "Trino 配额（最多同时跑几个查询）不能小于 0")
            @Max(value = Tenants.MAX_QUOTA, message = "Trino 配额（最多同时跑几个查询）不能大于 " + Tenants.MAX_QUOTA)
            Integer trinoQuota,
            @NotNull(message = "Spark 配额（最多同时跑几个查询）不能为空")
            @Min(value = 0, message = "Spark 配额（最多同时跑几个查询）不能小于 0")
            @Max(value = Tenants.MAX_QUOTA, message = "Spark 配额（最多同时跑几个查询）不能大于 " + Tenants.MAX_QUOTA)
            Integer sparkQuota,
            @NotEmpty(message = "允许清单里至少要有一个 Trino 转发组：每个资源组都要指定一个，只用 Spark 的租户也一样（表结构探测发到这里，Trino 配额可以是 0）")
            List<@jakarta.validation.constraints.Pattern(regexp = Validation.ROUTING_GROUP_REGEX,
                    message = "Trino 转发组只能用字母、数字、点、下划线和短横线，最多 64 个字符") String> trinoGroups,
            List<@jakarta.validation.constraints.Pattern(regexp = Validation.SPARK_POOL_NAME_REGEX,
                    message = "Spark 池名只能用小写字母、数字、下划线和短横线，2 到 64 个字符") String> sparkPools,
            List<@jakarta.validation.constraints.Pattern(regexp = MEMBER_VALUE_REGEX, message = "账号里不能有空格，最多 128 个字符")
                 @jakarta.validation.constraints.Pattern(regexp = "^(?i)(?!svc_).*$", message = "服务账号不能当租户管理员：租户管理员要用人的账号登录控制台") String> admins,
            @OneOf(value = {"NONE", "P0", "P1", "P2"}, message = "VIP 等级只能是 NONE、P0、P1、P2")
            String vipTier)
    {
        TenantBodyInput
        {
            trinoGroups = trinoGroups == null ? List.of() : trinoGroups.stream().sorted().toList();
            sparkPools = sparkPools == null ? List.of() : sparkPools.stream().sorted().toList();
            admins = admins == null ? List.of() : admins.stream().sorted().toList();
            vipTier = vipTier == null || vipTier.isBlank() ? "NONE" : vipTier.trim().toUpperCase(Locale.ROOT);
        }
    }

    private record MemberInput(
            @NotBlank(message = "归属类型不能为空")
            @Size(max = 16, message = "归属类型最多 16 个字符")
            @OneOf(value = {"DEPT", "PERSON"}, message = "归属类型只能是 DEPT、PERSON")
            String kind,
            @NotBlank(message = "部门编号或账号不能为空")
            @Size(max = 128, message = "部门编号或账号最多 128 个字符")
            @jakarta.validation.constraints.Pattern(regexp = MEMBER_VALUE_REGEX, message = "部门编号或账号里不能有空格")
            String value) {}

    private record KindParam(
            @NotBlank(message = "请指明是部门（DEPT）还是人（PERSON）")
            @OneOf(value = {"DEPT", "PERSON"}, message = "归属类型只能是 DEPT、PERSON")
            String kind) {}

    private final Jdbi jdbi;
    private final AuditLog audit;
    private final ResourceGroupHandler groups;
    private final EnterpriseDirectory directory;

    public TenantHandler(Jdbi jdbi, AuditLog audit, ResourceGroupHandler groups)
    {
        this(jdbi, audit, groups, null);
    }

    public TenantHandler(Jdbi jdbi, AuditLog audit, ResourceGroupHandler groups, EnterpriseDirectory directory)
    {
        this.jdbi = jdbi;
        this.audit = audit;
        this.groups = groups;
        this.directory = directory;
    }

    public void register(Router router, Restorers restorers)
    {
        router.get("/api/v1/tenants", ADMIN, this::list)
                .get("/api/v1/hr/lookup", ADMIN, this::hrLookup)
                .post("/api/v1/tenants", PLATFORM_ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> create(h, req.user(), body));
                })
                .get("/api/v1/tenants/{id}", ADMIN, this::get)
                .put("/api/v1/tenants/{id}", PLATFORM_ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> update(h, req.user(), req.path("id"), body).json());
                })
                .delete("/api/v1/tenants/{id}", PLATFORM_ADMIN, req -> jdbi.inTransaction(h -> delete(h, req.user(), req.path("id"))))
                .post("/api/v1/tenants/{id}/members", PLATFORM_ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> addMember(h, req.user(), req.path("id"), member(body), false));
                })
                .put("/api/v1/tenants/{id}/members", PLATFORM_ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> addMember(h, req.user(), req.path("id"), member(body), true));
                })
                .delete("/api/v1/tenants/{id}/members", PLATFORM_ADMIN, this::removeMember);
        restorers.registerPlatform(TARGET, Set.of("CREATE", "UPDATE"), this::restoreTenant);
        restorers.registerPlatform(MEMBER_TARGET, Restorers.ALL_CHANGES, this::restoreMember);
    }

    // ------------------------------------------------------------------ reads

    /** The tenants the caller may see; platform admins also get the forwarding groups and pools to choose from. */
    private Object list(Request req)
    {
        ConsoleUser user = req.user();
        return jdbi.withHandle(h -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("canEdit", user.platformAdmin());
            out.put("tenants", tenantsJson(h, user, null));
            if (user.platformAdmin()) {
                Map<String, Object> targets = new LinkedHashMap<>();
                targets.put("trinoGroups", Tenants.routingGroups(h));
                targets.put("sparkPools", Tenants.sparkPools(h));
                out.put("targets", targets);
            }
            return out;
        });
    }

    private Object get(Request req)
    {
        String id = req.path("id");
        ConsoleUser user = req.user();
        user.requireTenant(id);
        return jdbi.withHandle(h -> {
            List<Map<String, Object>> one = tenantsJson(h, user, id);
            if (one.isEmpty()) {
                throw ApiException.notFound("租户 " + id + " 不存在");
            }
            return one.getFirst();
        });
    }

    /** The tenants the caller may see (or just one), with members, resource groups and how many service accounts. */
    static List<Map<String, Object>> tenantsJson(Handle h, ConsoleUser user, String only)
    {
        Map<String, List<Map<String, Object>>> members = new TreeMap<>();
        h.createQuery("SELECT kind, value, tenant FROM uqp_tenant_member ORDER BY tenant, kind, value").mapToMap()
                .forEach(r -> members.computeIfAbsent(String.valueOf(r.get("tenant")), _ -> new ArrayList<>())
                        .add(Map.of("kind", String.valueOf(r.get("kind")), "value", String.valueOf(r.get("value")))));
        Map<String, List<String>> groupNames = new TreeMap<>();
        Map<String, String> defaults = new TreeMap<>();
        h.createQuery("SELECT name, tenant, is_default FROM uqp_resource_group ORDER BY name").mapToMap().forEach(r -> {
            String tenant = String.valueOf(r.get("tenant"));
            groupNames.computeIfAbsent(tenant, _ -> new ArrayList<>()).add(String.valueOf(r.get("name")));
            if (Rows.intOr(r.get("is_default"), 0) == 1) {
                defaults.putIfAbsent(tenant, String.valueOf(r.get("name")));
            }
        });
        Map<String, Long> accounts = new TreeMap<>();
        h.createQuery("SELECT tenant, COUNT(*) AS n FROM uqp_service_account WHERE workload <> 'CONSOLE' GROUP BY tenant").mapToMap()
                .forEach(r -> accounts.put(String.valueOf(r.get("tenant")), Rows.longOrNull(r.get("n"))));
        Map<String, Map<String, Object>> meta = new TreeMap<>();
        h.createQuery("SELECT id, updated_by, updated_at FROM uqp_tenant").mapToMap().forEach(r -> meta.put(String.valueOf(r.get("id")), r));

        List<Map<String, Object>> out = new ArrayList<>();
        for (Tenant t : Tenants.all(h)) {
            if ((only != null && !only.equals(t.id())) || !user.canSee(t.id())) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>(t.json());
            m.put("builtIn", Tenants.PUBLIC.equals(t.id()));
            m.put("members", members.getOrDefault(t.id(), List.of()));
            m.put("resourceGroups", groupNames.getOrDefault(t.id(), List.of()));
            m.put("defaultResourceGroup", defaults.get(t.id()));
            m.put("serviceAccounts", accounts.getOrDefault(t.id(), 0L));
            Map<String, Object> row = meta.getOrDefault(t.id(), Map.of());
            m.put("updatedBy", row.get("updated_by"));
            m.put("updatedAt", Rows.instant(row.get("updated_at")));
            out.add(m);
        }
        return out;
    }

    // ------------------------------------------------------------------ create, change, delete

    /** What a body sets on a tenant; on update, fields the body leaves out keep their current value. */
    record Input(
            String name,
            int trinoQuota,
            int sparkQuota,
            List<String> trinoGroups,
            List<String> sparkPools,
            List<String> admins,
            String vipTier,
            Map<String, String> isolation) {}

    static Input input(JsonNode body, Tenant current)
    {
        TenantBodyInput in = current == null
                ? Validation.bind(body, TenantBodyInput.class)
                : Validation.merge(body, current.json(), TenantBodyInput.class);
        Map<String, String> isolation = parseIsolationInput(body, current);
        return new Input(in.name(), in.trinoQuota(), in.sparkQuota(), in.trinoGroups(), in.sparkPools(), in.admins(), in.vipTier(), isolation);
    }

    private static Map<String, String> parseIsolationInput(JsonNode body, Tenant current)
    {
        Map<String, String> merged = new LinkedHashMap<>(current == null ? Tenants.defaultIsolation() : current.isolation());
        if (body == null || !body.has("isolation") || body.get("isolation").isNull()) {
            return Collections.unmodifiableMap(merged);
        }
        JsonNode node = body.get("isolation");
        if (!node.isObject()) {
            throw ApiException.invalid("isolation", "隔离策略格式不对，需为 JSON 对象");
        }
        for (var entry : node.properties()) {
            String dim = entry.getKey();
            if (!Tenants.ISOLATION_DIMENSIONS.contains(dim)) {
                throw ApiException.invalid("isolation", "不支持的隔离维度：" + dim);
            }
            JsonNode val = entry.getValue();
            if (val == null || !val.isTextual()) {
                throw ApiException.invalid("isolation", "隔离模式必须填写 SHARED、VIP_ELASTIC 或 DEDICATED");
            }
            String mode = val.asText().trim().toUpperCase(Locale.ROOT);
            if (!Tenants.ISOLATION_MODES.contains(mode)) {
                throw ApiException.invalid("isolation", "隔离模式只能是 SHARED、VIP_ELASTIC 或 DEDICATED");
            }
            merged.put(dim, mode);
        }
        return Collections.unmodifiableMap(merged);
    }

    /**
     * One save: the tenant, its quotas, allow-list and admins, and its default resource group ({@code defaultGroup},
     * prefilled: name {@code rg_<id>}, the first forwarding group and pool of the allow-list, the usual limits).
     */
    Map<String, Object> create(Handle h, ConsoleUser user, JsonNode body)
    {
        user.requirePlatformAdmin("新建租户");
        String id = Validation.bind(body, TenantIdInput.class).id();
        if (h.createQuery("SELECT 1 FROM uqp_tenant WHERE id = :id FOR UPDATE").bind("id", id).mapTo(Integer.class).findOne().isPresent()) {
            throw new ApiException(409, "NAME_TAKEN", "租户编号 " + id + " 已经有了，请换一个，或直接编辑它", "id", Map.of());
        }
        Input in = input(body, null);
        if (Tenants.PUBLIC.equals(id) && !in.admins().isEmpty()) {
            throw ApiException.invalid("admins", "公共租户仅平台管理员可见与管理，不能指派租户管理员");
        }
        requireTargets(h, in, Set.of(), Set.of());
        h.createUpdate("""
                        INSERT INTO uqp_tenant (id, name, trino_quota, spark_quota, vip_tier, isolation_json, updated_by, updated_at)
                        VALUES (:id, :name, :tq, :sq, :vip, :iso, :by, CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')
                        """)
                .bind("id", id)
                .bind("name", in.name())
                .bind("tq", in.trinoQuota())
                .bind("sq", in.sparkQuota())
                .bind("vip", in.vipTier())
                .bind("iso", Tenants.encodeIsolation(in.isolation()))
                .bind("by", user.account())
                .execute();
        writeAllow(h, id, Tenants.TRINO, List.of(), in.trinoGroups());
        writeAllow(h, id, Tenants.SPARK, List.of(), in.sparkPools());
        writeAdmins(h, id, List.of(), in.admins());
        Tenant created = Tenants.find(h, id).orElseThrow();
        audit.recordFor(h, id, user.account(), "CREATE", TARGET, id, AuditLog.change(null, created.json()));

        ObjectNode group = body.path("defaultGroup").isObject() ? ((ObjectNode) body.get("defaultGroup")).deepCopy() : Json.MAPPER.createObjectNode();
        if (!group.hasNonNull("name")) {
            group.put("name", "rg_" + id);
        }
        if (!group.hasNonNull("trinoGroup")) {
            group.put("trinoGroup", in.trinoGroups().getFirst());
        }
        if (!group.has("sparkPool") && !in.sparkPools().isEmpty()) {
            group.put("sparkPool", in.sparkPools().getFirst());
        }
        group.put("tenant", id);
        Map<String, Object> row;
        try {
            row = groups.create(h, user, group, true);
        }
        catch (ApiException e) {
            // The default group's fields are nested under defaultGroup in this request.
            throw e.field() == null ? e : new ApiException(e.status(), e.code(), "默认资源组：" + e.getMessage(), "defaultGroup." + e.field(), Map.of());
        }
        Map<String, Object> out = new LinkedHashMap<>(created.json());
        out.put("status", "ok");
        out.put("defaultResourceGroup", row.get("name"));
        return out;
    }

    /** Name, quotas, allow-list and admins; an allow-list entry a resource group of the tenant still uses stays. */
    Tenant update(Handle h, ConsoleUser user, String id, JsonNode body)
    {
        user.requirePlatformAdmin("修改租户");
        if (!Tenants.lock(h, id)) {
            throw ApiException.notFound("租户 " + id + " 不存在");
        }
        Tenant before = Tenants.find(h, id).orElseThrow();
        Input in = input(body, before);
        if (Tenants.PUBLIC.equals(id) && !in.admins().isEmpty()) {
            throw ApiException.invalid("admins", "公共租户仅平台管理员可见与管理，不能指派租户管理员");
        }
        for (String kind : List.of(Tenants.TRINO, Tenants.SPARK)) {
            List<String> wanted = Tenants.TRINO.equals(kind) ? in.trinoGroups() : in.sparkPools();
            for (String target : before.allowed(kind)) {
                if (wanted.contains(target)) {
                    continue;
                }
                List<String> using = Tenants.groupsUsing(h, id, kind, target);
                if (!using.isEmpty()) {
                    throw new ApiException(409, "IN_USE", "租户 " + id + " 的资源组 " + String.join("、", using) + " 还在用" + Tenants.label(kind, target)
                            + "，不能把它从允许清单里拿掉。先把这些资源组改到清单里别的" + (Tenants.TRINO.equals(kind) ? "转发组" : "池"),
                            Tenants.TRINO.equals(kind) ? "trinoGroups" : "sparkPools", Map.of("resourceGroups", using));
                }
            }
        }
        requireTargets(h, in, Set.copyOf(before.trinoGroups()), Set.copyOf(before.sparkPools()));
        h.createUpdate("""
                        UPDATE uqp_tenant
                        SET name = :name, trino_quota = :tq, spark_quota = :sq, vip_tier = :vip, isolation_json = :iso,
                            updated_by = :by, updated_at = CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC'
                        WHERE id = :id
                        """)
                .bind("id", id)
                .bind("name", in.name())
                .bind("tq", in.trinoQuota())
                .bind("sq", in.sparkQuota())
                .bind("vip", in.vipTier())
                .bind("iso", Tenants.encodeIsolation(in.isolation()))
                .bind("by", user.account())
                .execute();
        writeAllow(h, id, Tenants.TRINO, before.trinoGroups(), in.trinoGroups());
        writeAllow(h, id, Tenants.SPARK, before.sparkPools(), in.sparkPools());
        writeAdmins(h, id, before.admins(), in.admins());
        Tenant after = Tenants.find(h, id).orElseThrow();
        audit.recordFor(h, id, user.account(), "UPDATE", TARGET, id, AuditLog.change(before.json(), after.json()));
        return after;
    }

    /** New allow-list entries must name a forwarding group with Trino clusters or a registered Spark pool. */
    private static void requireTargets(Handle h, Input in, Set<String> trinoBefore, Set<String> sparkBefore)
    {
        for (String target : in.trinoGroups()) {
            if (!trinoBefore.contains(target)) {
                Tenants.requireTarget(h, Tenants.TRINO, target, "trinoGroups");
            }
        }
        for (String target : in.sparkPools()) {
            if (!sparkBefore.contains(target)) {
                Tenants.requireTarget(h, Tenants.SPARK, target, "sparkPools");
            }
        }
    }

    private static void writeAllow(Handle h, String tenant, String kind, List<String> before, List<String> after)
    {
        for (String target : before) {
            if (!after.contains(target)) {
                h.createUpdate("DELETE FROM uqp_tenant_allow WHERE tenant = :t AND kind = :k AND target = :g")
                        .bind("t", tenant).bind("k", kind).bind("g", target).execute();
            }
        }
        for (String target : after) {
            if (!before.contains(target)) {
                h.createUpdate("INSERT INTO uqp_tenant_allow (tenant, kind, target) VALUES (:t, :k, :g)")
                        .bind("t", tenant).bind("k", kind).bind("g", target).execute();
            }
        }
    }

    private static void writeAdmins(Handle h, String tenant, List<String> before, List<String> after)
    {
        for (String account : before) {
            if (!after.contains(account)) {
                h.createUpdate("DELETE FROM uqp_tenant_admin WHERE tenant = :t AND account = :a").bind("t", tenant).bind("a", account).execute();
            }
        }
        for (String account : after) {
            if (!before.contains(account)) {
                h.createUpdate("INSERT INTO uqp_tenant_admin (tenant, account) VALUES (:t, :a)").bind("t", tenant).bind("a", account).execute();
            }
        }
    }

    /**
     * Only once no department, person or service account points at the tenant. Its rules, temporary raises, resource
     * groups (the default one too), allow-list and admins go with it; each removal is in the change log.
     */
    Map<String, Object> delete(Handle h, ConsoleUser user, String id)
    {
        user.requirePlatformAdmin("删除租户");
        if (Tenants.PUBLIC.equals(id)) {
            throw ApiException.conflict("PROTECTED", "公共租户是平台自带的，没有归属的账号都算它的，不能删除");
        }
        if (!Tenants.lock(h, id)) {
            throw ApiException.notFound("租户 " + id + " 不存在");
        }
        Tenant before = Tenants.find(h, id).orElseThrow();
        List<String> accounts = h.createQuery("SELECT account FROM uqp_service_account WHERE tenant = :t ORDER BY account").bind("t", id).mapTo(String.class).list();
        int members = h.createQuery("SELECT COUNT(*) FROM uqp_tenant_member WHERE tenant = :t").bind("t", id).mapTo(Integer.class).one();
        if (!accounts.isEmpty() || members > 0) {
            List<String> reasons = new ArrayList<>();
            if (members > 0) {
                reasons.add(members + " 个部门或人归它");
            }
            if (!accounts.isEmpty()) {
                reasons.add("服务账号 " + String.join("、", accounts) + " 属于它");
            }
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("members", members);
            details.put("serviceAccounts", accounts);
            throw new ApiException(409, "IN_USE", "租户 " + id + " 还有" + String.join("，", reasons)
                    + "。先把归属删掉、把服务账号迁到别的租户，再删这个租户；删掉归属后，这些人按上级部门的租户或公共租户算", null, details);
        }
        List<Map<String, Object>> groupRows = h.createQuery("SELECT * FROM uqp_resource_group WHERE tenant = :t ORDER BY name FOR UPDATE").bind("t", id).mapToMap().list();
        List<String> groupNames = groupRows.stream().map(r -> String.valueOf(r.get("name"))).toList();
        List<Long> ruleIds = new ArrayList<>();
        List<Long> overrideIds = new ArrayList<>();
        if (!groupNames.isEmpty()) {
            for (Map<String, Object> rule : h.createQuery("SELECT * FROM uqp_rg_rule WHERE resource_group IN (<g>) ORDER BY id FOR UPDATE")
                    .bindList("g", groupNames).mapToMap().list()) {
                long ruleId = Rows.longOrNull(rule.get("id"));
                h.createUpdate("DELETE FROM uqp_rg_rule WHERE id = :id").bind("id", ruleId).execute();
                audit.recordFor(h, id, user.account(), "DELETE", RuleHandler.TARGET, String.valueOf(ruleId),
                        AuditLog.change(Governance.ruleJson(Governance.rule(rule)), null));
                ruleIds.add(ruleId);
            }
        }
        for (Map<String, Object> raise : h.createQuery("""
                        SELECT *, expires_at > (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') AS active
                        FROM uqp_quota_override WHERE grant_tenant = :t
                           OR resource_group IN (SELECT name FROM uqp_resource_group WHERE tenant = :t)
                        ORDER BY id FOR UPDATE
                        """).bind("t", id).mapToMap().list()) {
            long raiseId = Rows.longOrNull(raise.get("id"));
            h.createUpdate("DELETE FROM uqp_quota_override WHERE id = :id").bind("id", raiseId).execute();
            audit.recordFor(h, id, user.account(), "DELETE", QuotaOverrideHandler.TARGET, String.valueOf(raiseId),
                    AuditLog.change(QuotaOverrideHandler.json(raise), null));
            overrideIds.add(raiseId);
        }
        for (Map<String, Object> group : groupRows) {
            h.createUpdate("DELETE FROM uqp_resource_group WHERE name = :n").bind("n", group.get("name")).execute();
            audit.recordFor(h, id, user.account(), "DELETE", ResourceGroupHandler.TARGET, String.valueOf(group.get("name")),
                    AuditLog.change(Governance.groupJson(Governance.group(group)), null));
        }
        h.createUpdate("DELETE FROM uqp_tenant_allow WHERE tenant = :t").bind("t", id).execute();
        h.createUpdate("DELETE FROM uqp_tenant_admin WHERE tenant = :t").bind("t", id).execute();
        h.createUpdate("DELETE FROM uqp_datasource_tenant_grant WHERE tenant = :t").bind("t", id).execute();
        h.createUpdate("UPDATE uqp_adapter_group SET owner_tenant = NULL WHERE owner_tenant = :t").bind("t", id).execute();
        h.createUpdate("DELETE FROM uqp_tenant WHERE id = :t").bind("t", id).execute();
        audit.recordFor(h, id, user.account(), "DELETE", TARGET, id, AuditLog.change(before.json(), null));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("id", id);
        out.put("deletedResourceGroups", groupNames);
        out.put("deletedRules", ruleIds);
        out.put("deletedOverrides", overrideIds);
        return out;
    }

    /** Restores a tenant to an earlier value; the value before its creation is "no tenant", so restoring deletes it. */
    void restoreTenant(Handle h, ConsoleUser user, String id, JsonNode value)
    {
        if (value == null) {
            delete(h, user, id);
            return;
        }
        if (!Tenants.exists(h, id)) {
            throw ApiException.conflict("NOT_RESTORABLE", "租户 " + id + " 已经删掉了，不能从变更记录恢复；请在「租户」页重新新建");
        }
        update(h, user, id, value);
    }

    // ------------------------------------------------------------------ members

    record Member(String kind, String value)
    {
        String describe()
        {
            return ("DEPT".equals(kind) ? "部门 " : "账号 ") + value;
        }

        String id()
        {
            return kind + "/" + value;
        }

        Map<String, Object> json(String tenant)
        {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", kind);
            m.put("value", value);
            m.put("tenant", tenant);
            return m;
        }
    }

    static Member member(JsonNode body)
    {
        MemberInput in = Validation.bind(body, MemberInput.class);
        String kind = in.kind().toUpperCase(Locale.ROOT);
        String value = in.value();
        if ("PERSON".equals(kind)) {
            checkPersonAccount("value", value, "服务账号按登记时选的租户归属，不在这里设");
        }
        return new Member(kind, value);
    }

    static void checkPersonAccount(String field, String account, String serviceAccountMessage)
    {
        if (!MEMBER_VALUE.matcher(account).matches()) {
            throw ApiException.invalid(field, "账号里不能有空格，最多 128 个字符");
        }
        if (account.toLowerCase(Locale.ROOT).startsWith("svc_")) {
            throw ApiException.invalid(field, serviceAccountMessage);
        }
    }

    private static Optional<String> memberTenant(Handle h, Member m)
    {
        return h.createQuery("SELECT tenant FROM uqp_tenant_member WHERE kind = :k AND value = :v FOR UPDATE")
                .bind("k", m.kind())
                .bind("v", m.value())
                .mapTo(String.class)
                .findOne();
    }

    /**
     * A department or person goes to this tenant, which must have a default group. A member of another tenant is moved
     * only when {@code move} is set (PUT); otherwise the answer names the tenant it belongs to (409 MEMBER_TAKEN).
     */
    Map<String, Object> addMember(Handle h, ConsoleUser user, String tenant, Member m, boolean move)
    {
        user.requirePlatformAdmin("设置归属");
        if (!Tenants.lock(h, tenant)) {
            throw ApiException.notFound("租户 " + tenant + " 不存在");
        }
        Tenants.requireDefaultGroup(h, tenant, "value");
        Optional<String> owner = memberTenant(h, m);
        if (owner.isPresent() && owner.get().equals(tenant)) {
            throw new ApiException(409, "ALREADY_EXISTS", m.describe() + " 已经归这个租户了", "value", Map.of());
        }
        if (owner.isPresent() && !move) {
            throw new ApiException(409, "MEMBER_TAKEN", m.describe() + " 已经归租户 " + owner.get() + " 了；"
                    + ("DEPT".equals(m.kind()) ? "一个部门" : "一个人") + "只能归一个租户。要改归这个租户，请确认把它移过来",
                    "value", Map.of("tenant", owner.get()));
        }
        if (owner.isEmpty() && move) {
            throw ApiException.notFound(m.describe() + " 还没归任何租户，请直接添加");
        }
        if (owner.isPresent()) {
            h.createUpdate("UPDATE uqp_tenant_member SET tenant = :t WHERE kind = :k AND value = :v")
                    .bind("k", m.kind()).bind("v", m.value()).bind("t", tenant).execute();
            audit.recordFor(h, tenant, user.account(), "UPDATE", MEMBER_TARGET, m.id(), AuditLog.change(m.json(owner.get()), m.json(tenant)));
        }
        else {
            h.createUpdate("INSERT INTO uqp_tenant_member (kind, value, tenant) VALUES (:k, :v, :t)")
                    .bind("k", m.kind()).bind("v", m.value()).bind("t", tenant).execute();
            audit.recordFor(h, tenant, user.account(), "CREATE", MEMBER_TARGET, m.id(), AuditLog.change(null, m.json(tenant)));
        }
        Map<String, Object> out = new LinkedHashMap<>(m.json(tenant));
        out.put("status", "ok");
        out.put("from", owner.orElse(null));
        return out;
    }

    private Object removeMember(Request req)
    {
        String tenant = req.path("id");
        String kind = Validation.validate(new KindParam(req.query("kind"))).kind().toUpperCase(Locale.ROOT);
        String value = req.query("value");
        if (value == null) {
            throw ApiException.invalid("value", "请指明部门编号或账号");
        }
        Member m = new Member(kind, value);
        return jdbi.inTransaction(h -> {
            removeMember(h, req.user(), tenant, m);
            Map<String, Object> out = new LinkedHashMap<>(m.json(tenant));
            out.put("status", "ok");
            return out;
        });
    }

    /** After removal the people fall back to the tenant of a higher department, or the public tenant (LLD 11.2). */
    void removeMember(Handle h, ConsoleUser user, String tenant, Member m)
    {
        user.requirePlatformAdmin("设置归属");
        int deleted = h.createUpdate("DELETE FROM uqp_tenant_member WHERE kind = :k AND value = :v AND tenant = :t")
                .bind("k", m.kind()).bind("v", m.value()).bind("t", tenant).execute();
        if (deleted == 0) {
            throw ApiException.notFound(m.describe() + " 不归租户 " + tenant);
        }
        audit.recordFor(h, tenant, user.account(), "DELETE", MEMBER_TARGET, m.id(), AuditLog.change(m.json(tenant), null));
    }

    /** {@code DEPT/D12} or {@code PERSON/li}: back to the tenant it belonged to, or no tenant. */
    void restoreMember(Handle h, ConsoleUser user, String targetId, JsonNode value)
    {
        int slash = targetId.indexOf('/');
        if (slash < 1) {
            throw ApiException.conflict("NOT_RESTORABLE", "这条归属记录的编号看不懂：" + targetId);
        }
        Member m = new Member(targetId.substring(0, slash), targetId.substring(slash + 1));
        Optional<String> owner = h.createQuery("SELECT tenant FROM uqp_tenant_member WHERE kind = :k AND value = :v")
                .bind("k", m.kind()).bind("v", m.value()).mapTo(String.class).findOne();
        if (value == null) {
            if (owner.isPresent()) {
                removeMember(h, user, owner.get(), m);
            }
            return;
        }
        String tenant = value.path("tenant").asText("");
        if (!owner.map(tenant::equals).orElse(false)) {
            addMember(h, user, tenant, m, owner.isPresent());
        }
    }

    /** {@code GET /api/v1/hr/lookup?account=}: looks up an account's HR dept path, data roles and resolved tenant. */
    private Object hrLookup(Request req)
    {
        String account = req.query("account");
        if (account == null || account.isBlank()) {
            throw ApiException.invalid("account", "请填写要查询的个人账号或工号");
        }
        account = account.trim();
        if (account.length() > 128 || !MEMBER_VALUE.matcher(account).matches()) {
            throw ApiException.invalid("account", "账号里不能有空格，最多 128 个字符");
        }
        List<String> warnings = new ArrayList<>();
        List<String> deptPath = List.of();
        boolean knownInHr = false;
        Set<String> dataRoles = Set.of();
        if (directory != null) {
            try {
                Optional<List<String>> path = directory.deptPath(account);
                if (path.isPresent()) {
                    knownInHr = true;
                    deptPath = path.get();
                }
                else {
                    warnings.add("HR 中未查到该账号，将按无部门归属处理");
                }
            }
            catch (IOException e) {
                warnings.add("HR 服务暂不可达，无法获取实时部门链");
            }
            try {
                dataRoles = directory.dataRoles(account);
            }
            catch (IOException e) {
                warnings.add("权限中心暂不可达，无法获取实时数据角色");
            }
        }
        else {
            warnings.add("未配置 HR/权限中心地址");
        }
        final String acc = account;
        final List<String> resolvedDeptPath = deptPath;
        String tenant = jdbi.withHandle(h -> {
            boolean isService = Governance.exists(h, "uqp_service_account", "account", acc) || acc.startsWith("svc_");
            return TenantResolver.resolve(TenantResolver.load(h), acc, isService, resolvedDeptPath);
        });
        ConsoleUser user = req.user();
        if (!user.canSee(tenant)) {
            throw ApiException.forbidden("NOT_YOUR_TENANT", acc + " 归属租户 " + tenant + "，你无权查看该账号的 HR 归属信息");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("account", acc);
        out.put("tenant", tenant);
        out.put("knownInHr", knownInHr);
        out.put("deptPath", deptPath);
        out.put("dataRoles", List.copyOf(new TreeSet<>(dataRoles)));
        out.put("warnings", warnings);
        return out;
    }
}
