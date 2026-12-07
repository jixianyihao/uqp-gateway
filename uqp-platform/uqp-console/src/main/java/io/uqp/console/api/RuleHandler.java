package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.clients.EnterpriseDirectory;
import io.uqp.console.db.Rows;
import io.uqp.console.db.Sql;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Request;
import io.uqp.console.http.Router;
import io.uqp.console.policy.QuotaOverride;
import io.uqp.console.policy.ResourceGroup;
import io.uqp.console.policy.ResourceGroupMatcher;
import io.uqp.console.policy.ResourceGroupMatcher.Identity;
import io.uqp.console.policy.ResourceGroupMatcher.Match;
import io.uqp.console.policy.ResourceGroupMatcher.TenantView;
import io.uqp.console.tenant.TenantResolver;
import io.uqp.console.tenant.Tenants;
import io.uqp.console.validation.OneOf;
import io.uqp.console.validation.TimeWindow;
import io.uqp.console.validation.Validation;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static io.uqp.console.http.Router.Access.ADMIN;

/**
 * 分组规则: list, create, update, delete, and 试算 (which group a query of an account would get, and its limits).
 * A rule belongs to the tenant of its resource group: a tenant admin works only on his tenants' rules, a rule that
 * points to a group of another tenant needs that tenant too, and priorities are unique within a tenant. 试算 first
 * finds the account's tenant the way the gateway does, then matches only that tenant's rules and default group.
 */
public final class RuleHandler
{
    static final String TARGET = "rule";
    private static final String TABLE = "uqp_rg_rule";

    private record RuleInput(
            @NotNull(message = "优先级不能为空")
            @Min(value = 0, message = "优先级不能小于 0")
            Integer priority,
            @NotBlank(message = "资源组不能为空")
            @Size(max = 64, message = "资源组最多 64 个字符")
            String resourceGroup,
            List<String> accounts,
            List<String> dataRoles,
            List<String> depts,
            List<@OneOf(value = {"ADHOC", "AGENT", "ETL", "SERVING"}, message = "负载类型只能是 ADHOC、AGENT、ETL、SERVING") String> workloads,
            List<String> dataSources,
            List<@TimeWindow(message = "时间段写法不对，要写成 09:00-18:00 这样；跨午夜可写 22:00-06:00") String> timeWindows)
    {
        RuleInput
        {
            accounts = accounts == null ? List.of() : accounts;
            dataRoles = dataRoles == null ? List.of() : dataRoles;
            depts = depts == null ? List.of() : depts;
            workloads = workloads == null ? List.of() : workloads.stream().map(s -> s.toUpperCase(Locale.ROOT)).distinct().toList();
            dataSources = dataSources == null ? List.of() : dataSources;
            timeWindows = timeWindows == null ? List.of() : timeWindows;
        }

        Map<String, Object> toRow()
        {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("priority", priority);
            row.put("resource_group", resourceGroup);
            row.put("accounts", Rows.toJsonText(accounts));
            row.put("data_roles", Rows.toJsonText(dataRoles));
            row.put("depts", Rows.toJsonText(depts));
            row.put("workloads", Rows.toJsonText(workloads));
            row.put("data_sources", Rows.toJsonText(dataSources));
            row.put("time_windows", Rows.toJsonText(timeWindows));
            return row;
        }
    }

    private record PreviewInput(
            @NotBlank(message = "账号不能为空")
            @Size(max = 128, message = "账号最多 128 个字符")
            String account,
            @Size(max = 16, message = "负载类型最多 16 个字符")
            @OneOf(value = {"ADHOC", "AGENT", "CONSOLE", "ETL", "SERVING"}, message = "负载类型只能是 ADHOC、AGENT、CONSOLE、ETL、SERVING")
            String workload,
            @Size(max = 64, message = "数据源最多 64 个字符")
            String dataSource) {}

    private final Jdbi jdbi;
    private final AuditLog audit;
    private final EnterpriseDirectory directory;
    private final ZoneOffset dayOffset;
    private final Clock clock;

    public RuleHandler(Jdbi jdbi, AuditLog audit, EnterpriseDirectory directory, ZoneOffset dayOffset, Clock clock)
    {
        this.jdbi = jdbi;
        this.audit = audit;
        this.directory = directory;
        this.dayOffset = dayOffset;
        this.clock = clock;
    }

    public void register(Router router, Restorers restorers)
    {
        router.get("/api/v1/rules", ADMIN, this::list)
                .post("/api/v1/rules", ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> Map.of("status", "ok", "id", create(h, req.user(), body, null)));
                })
                .post("/api/v1/rules/preview", ADMIN, this::preview)
                .put("/api/v1/rules/{id}", ADMIN, req -> {
                    long id = ruleId(req);
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> {
                        update(h, req.user(), id, body);
                        return Map.of("status", "ok", "id", id);
                    });
                })
                .delete("/api/v1/rules/{id}", ADMIN, req -> {
                    long id = ruleId(req);
                    return jdbi.inTransaction(h -> {
                        delete(h, req.user(), id);
                        return Map.of("status", "ok", "id", id);
                    });
                });
        restorers.register(TARGET, Restorers.ALL_CHANGES, this::restore);
    }

    /** {@code ?tenant=}: the rules of the tenants the caller may see, or of one tenant; each names its tenant. */
    private Object list(Request req)
    {
        ConsoleUser user = req.user();
        String only = user.listFilter(req.query("tenant"));
        return jdbi.withHandle(h -> {
            Map<String, ResourceGroup> groups = Governance.groups(h);
            List<Map<String, Object>> out = new ArrayList<>();
            for (var rule : Governance.rules(h)) {
                ResourceGroup g = groups.get(rule.resourceGroup());
                String tenant = g == null ? null : g.tenant();
                if (!user.canSee(tenant) || (only != null && !only.equals(tenant))) {
                    continue;
                }
                Map<String, Object> m = Governance.ruleJson(rule);
                m.put("tenant", tenant);
                out.add(m);
            }
            return Map.of("rules", out);
        });
    }

    private static Map<String, Object> defaults()
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("priority", 100);
        m.put("resourceGroup", null);
        for (String key : List.of("accounts", "dataRoles", "depts", "workloads", "dataSources", "timeWindows")) {
            m.put(key, List.of());
        }
        return m;
    }

    /**
     * Creates a rule in its group's tenant.
     *
     * @param id the id to use (restoring a deleted rule keeps its id), or null for a new one
     * @return the rule's id
     */
    long create(Handle h, ConsoleUser user, JsonNode body, Long id)
    {
        RuleInput in = Validation.merge(body, defaults(), RuleInput.class);
        Map<String, Object> row = new LinkedHashMap<>();
        if (id != null) {
            row.put("id", id);
        }
        row.putAll(in.toRow());
        String tenant = check(h, user, body, row, null, null);
        long created;
        if (id != null) {
            Sql.insert(h, TABLE, row);
            created = id;
        }
        else {
            created = Sql.insertReturningId(h, TABLE, row);
            row.put("id", created);
        }
        audit.recordFor(h, tenant, user.account(), "CREATE", TARGET, String.valueOf(created), AuditLog.change(null, Governance.ruleJson(Governance.rule(row))));
        return created;
    }

    /** Changes a rule of a tenant the caller administers; pointing it at another tenant's group needs that tenant too. */
    void update(Handle h, ConsoleUser user, long id, JsonNode body)
    {
        Map<String, Object> current = load(h, id);
        String before = Tenants.tenantOfGroup(h, Objects.toString(current.get("resource_group"), "")).orElse(null);
        user.requireTenant(before);
        RuleInput in = Validation.merge(body, Governance.ruleJson(Governance.rule(current)), RuleInput.class);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", id);
        row.putAll(in.toRow());
        String tenant = check(h, user, body, row, id, before);
        Sql.update(h, TABLE, row, Set.of("id"));
        audit.recordFor(h, tenant, user.account(), "UPDATE", TARGET, String.valueOf(id),
                AuditLog.change(Governance.ruleJson(Governance.rule(current)), Governance.ruleJson(Governance.rule(row))));
    }

    void delete(Handle h, ConsoleUser user, long id)
    {
        Map<String, Object> current = load(h, id);
        String tenant = Tenants.tenantOfGroup(h, Objects.toString(current.get("resource_group"), "")).orElse(null);
        user.requireTenant(tenant);
        h.createUpdate("DELETE FROM uqp_rg_rule WHERE id = :id").bind("id", id).execute();
        audit.recordFor(h, tenant, user.account(), "DELETE", TARGET, String.valueOf(id), AuditLog.change(Governance.ruleJson(Governance.rule(current)), null));
    }

    /** Back to an earlier value through create, update or delete; a deleted rule comes back with its id. */
    void restore(Handle h, ConsoleUser user, String targetId, JsonNode value)
    {
        long id;
        try {
            id = Long.parseLong(targetId);
        }
        catch (NumberFormatException e) {
            throw ApiException.conflict("NOT_RESTORABLE", "规则编号看不懂：" + targetId);
        }
        boolean exists = Governance.exists(h, TABLE, "id", id);
        if (value == null) {
            if (exists) {
                delete(h, user, id);
            }
            return;
        }
        if (exists) {
            update(h, user, id, value);
        }
        else {
            create(h, user, value, id);
        }
    }

    /**
     * The group must exist and belong to a tenant the caller administers, and the priority must be free within that
     * tenant (checked on create, when the priority is set, and when the rule moves to another tenant's group).
     *
     * @param before the tenant of the rule's group before this change, or null on create
     * @return the rule's tenant
     */
    private static String check(Handle h, ConsoleUser user, JsonNode body, Map<String, Object> row, Long id, String before)
    {
        Object group = row.get("resource_group");
        if (group == null) {
            throw ApiException.invalid("resourceGroup", "资源组不能为空");
        }
        String tenant = Tenants.tenantOfGroup(h, group.toString())
                .orElseThrow(() -> ApiException.invalid("resourceGroup", "资源组 " + group + " 不存在，请先在「资源组」里建好"));
        user.requireTenant(tenant);
        if (id == null || body.has("priority") || !tenant.equals(before)) {
            int priority = Rows.intOr(row.get("priority"), 100);
            Optional<Long> taken = h.createQuery("""
                            SELECT r.id FROM uqp_rg_rule r JOIN uqp_resource_group g ON g.name = r.resource_group
                            WHERE g.tenant = :t AND r.priority = :p AND r.id <> :id ORDER BY r.id LIMIT 1
                            """)
                    .bind("t", tenant)
                    .bind("p", priority)
                    .bind("id", id == null ? -1L : id)
                    .mapTo(Long.class)
                    .findOne();
            if (taken.isPresent()) {
                throw new ApiException(409, "PRIORITY_TAKEN",
                        "租户 " + tenant + " 里优先级 " + priority + " 已经被规则 " + taken.get() + " 用了，请换一个数字（数字越小越先匹配）",
                        "priority", Map.of("ruleId", taken.get()));
            }
        }
        return tenant;
    }

    private static Map<String, Object> load(Handle h, long id)
    {
        return h.createQuery("SELECT * FROM uqp_rg_rule WHERE id = :id FOR UPDATE")
                .bind("id", id)
                .mapToMap()
                .findOne()
                .orElseThrow(() -> ApiException.notFound("规则 " + id + " 不存在，可能已被删除"));
    }

    private static long ruleId(Request req)
    {
        try {
            return Long.parseLong(req.path("id"));
        }
        catch (NumberFormatException e) {
            throw ApiException.notFound("规则 " + req.path("id") + " 不存在");
        }
    }

    // ------------------------------------------------------------------ 试算

    private record Facts(
            Map<String, Object> serviceAccount,
            boolean dataSourceKnown,
            Map<String, ResourceGroup> groups,
            Governance.GatewayRules rules,
            List<QuotaOverride> overrides,
            TenantResolver.Snapshot tenancy) {}

    /** Service-account workloads the analytic entry accepts (UqpAuthService); others get 403 WRONG_ENTRY. */
    private static final Set<String> ANALYTIC_SERVICE_WORKLOADS = Set.of("ETL", "AGENT");

    private Object preview(Request req)
            throws IOException
    {
        JsonNode body = req.json();
        PreviewInput in = Validation.bind(body, PreviewInput.class);
        String account = in.account();
        Validation.requireSafeAccount("account", account);
        String requestedWorkload = in.workload() == null ? null : in.workload().toUpperCase(Locale.ROOT);
        String dataSource = in.dataSource();
        Instant at = parseAt(body.get("at"), dayOffset, clock);

        Facts facts = jdbi.withHandle(h -> new Facts(
                h.createQuery("SELECT * FROM uqp_service_account WHERE account = :a").bind("a", account).mapToMap().findOne().orElse(null),
                dataSource == null || Governance.exists(h, "uqp_datasource", "cid", dataSource),
                Governance.groups(h),
                Governance.gatewayRules(h),
                Governance.activeOverrides(h),
                TenantResolver.load(h)));

        List<String> warnings = new ArrayList<>();
        Map<String, Object> sa = facts.serviceAccount();
        // The gateway knows service accounts by their JWT; registered accounts and svc_ names are service accounts here.
        boolean service = sa != null || account.startsWith("svc_");
        String workload;
        List<String> deptPath;
        if (service) {
            // UqpAuthService: a service account's workload is its registered one, upper-cased.
            String registered = sa == null ? "ETL" : Objects.toString(sa.get("workload"), "").trim().toUpperCase(Locale.ENGLISH);
            workload = requestedWorkload != null ? requestedWorkload : registered;
            deptPath = sa == null ? List.of() : Rows.stringList(sa.get("dept_path"));
            if (sa == null) {
                warnings.add("这个服务账号还没登记，网关会拒绝它的查询（401）");
            }
            else if (!"ACTIVE".equalsIgnoreCase(Objects.toString(sa.get("status"), ""))) {
                warnings.add("这个服务账号已停用，网关会拒绝它的所有查询");
            }
            else if (!ANALYTIC_SERVICE_WORKLOADS.contains(registered)) {
                warnings.add("负载类型是 " + registered + " 的服务账号不能走分析入口，网关会拒绝它的查询（403）");
            }
        }
        else {
            workload = "ADHOC";
            if (requestedWorkload != null && !"ADHOC".equals(requestedWorkload)) {
                warnings.add("个人账号的查询一律按 ADHOC（人工查询）计算，所选负载类型没有用上");
            }
            deptPath = personDeptPath(account, warnings);
        }
        Set<String> roles;
        try {
            roles = directory.dataRoles(account);
        }
        catch (IOException e) {
            roles = Set.of();
            warnings.add("权限中心暂时查不到数据角色，按没有角色计算（网关这时也会这样算）");
        }
        if (!facts.dataSourceKnown()) {
            warnings.add("数据源 " + dataSource + " 不存在，网关会直接拒绝这样的查询");
        }

        if (!facts.rules().skipped().isEmpty()) {
            warnings.add("规则 " + facts.rules().skipped().stream().map(String::valueOf).collect(Collectors.joining("、"))
                    + " 的内容网关读不懂，网关会跳过它们；请重新编辑保存");
        }
        // 试算 only for the caller's own tenants' members; the gateway matches only that tenant's rules and default group.
        String tenant = TenantResolver.resolve(facts.tenancy(), account, service, deptPath);
        ConsoleUser user = req.user();
        if (!user.canSee(tenant)) {
            throw ApiException.forbidden("NOT_YOUR_TENANT", "你无权试算该账号的查询分组");
        }
        TenantView view = ResourceGroupMatcher.ofTenant(tenant, facts.rules().rules(), facts.groups());
        Match match = ResourceGroupMatcher.match(view.rules(), view.groups(), facts.overrides(),
                new Identity(account, workload, roles, deptPath), dataSource, at, dayOffset);
        if (match.reason() == ResourceGroupMatcher.Reason.NONE) {
            warnings.add("没有命中租户 " + tenant + " 的任何规则，这个租户也没有默认资源组：网关会拒绝这个查询（503）。请到「资源组」给它设一个默认资源组");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("account", account);
        out.put("tenant", tenant);
        out.put("accountType", service ? "SERVICE" : "PERSON");
        out.put("workload", workload);
        out.put("dataRoles", List.copyOf(new TreeSet<>(roles)));
        out.put("deptPath", deptPath);
        out.put("dataSource", dataSource);
        out.put("at", at);
        out.put("matchedRule", match.rule() == null ? null : Map.of("id", match.rule().id(), "priority", match.rule().priority()));
        out.put("resourceGroup", match.effective() == null ? null : match.effective().name());
        out.put("reason", match.reason().name());
        out.put("overridesApplied", match.overridesApplied());
        out.put("effective", match.effective() == null ? null : Governance.groupJson(match.effective()));
        out.put("warnings", warnings);
        return out;
    }

    private List<String> personDeptPath(String account, List<String> warnings)
    {
        try {
            Optional<List<String>> path = directory.deptPath(account);
            if (path.isEmpty()) {
                warnings.add("HR 里查不到这个人，按没有部门计算");
            }
            return path.orElse(List.of());
        }
        catch (IOException e) {
            warnings.add("HR 暂时查不到部门，按没有部门计算（网关这时也会这样算）");
            return List.of();
        }
    }

    /**
     * The moment to evaluate: absent means now; an ISO instant or offset date-time is taken as is; a local date-time
     * ({@code 2026-12-01T09:30}) or a clock time ({@code 09:30}, today) is read in the usage day offset.
     */
    static Instant parseAt(JsonNode value, ZoneOffset offset, Clock clock)
    {
        if (value == null || value.isNull() || (value.isTextual() && value.asText().isBlank())) {
            return clock.instant();
        }
        if (value.isIntegralNumber()) {
            return Instant.ofEpochMilli(value.longValue());
        }
        String s = value.asText().trim();
        try {
            return OffsetDateTime.parse(s).toInstant();
        }
        catch (DateTimeParseException ignored) {
            // try the next form
        }
        try {
            return LocalDateTime.parse(s).toInstant(offset);
        }
        catch (DateTimeParseException ignored) {
            // try the next form
        }
        try {
            LocalTime time = LocalTime.parse(s);
            return LocalDate.now(clock.withZone(offset)).atTime(time).toInstant(offset);
        }
        catch (DateTimeParseException ignored) {
            throw ApiException.invalid("at", "时间要写成 2026-12-01T09:30 或 09:30 这样");
        }
    }
}
