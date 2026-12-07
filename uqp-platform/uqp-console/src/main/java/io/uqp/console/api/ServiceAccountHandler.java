package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.console.ServiceTokenService;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.db.Rows;
import io.uqp.console.db.Sql;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Request;
import io.uqp.console.http.Router;
import io.uqp.console.tenant.Tenants;
import io.uqp.console.validation.OneOf;
import io.uqp.console.validation.Validation;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static io.uqp.console.http.Router.Access.ADMIN;
import static io.uqp.console.http.Router.Access.PLATFORM_ADMIN;

/**
 * 服务账号: registration, tokens (list, issue, revoke) and 在线入口可用的数据源 (serving grants). An account belongs to one
 * tenant, chosen when it is registered; that tenant must have a default resource group. A tenant admin registers,
 * changes and issues standard tokens only for his tenants' accounts; moving an account to another tenant and the
 * website grants stay with platform admins. The console's own account svc_uqp_console is platform-only.
 */
public final class ServiceAccountHandler
{
    static final String TARGET = "service-account";
    static final String GRANT_TARGET = "serving-grant";
    private static final long MIN_TTL_SECONDS = 60;
    private static final long MAX_TTL_SECONDS = 365L * 24 * 3600;
    private static final long DEFAULT_TTL_SECONDS = MAX_TTL_SECONDS;
    /** Trusted tokens skip the network check (HLD 3.4: short-lived, issued by admins), so they live at most 7 days. */
    static final long MAX_TRUSTED_TTL_SECONDS = 7L * 24 * 3600;
    private static final String CONSOLE_WORKLOAD = "CONSOLE";

    private record KeyInput(
            @NotBlank(message = "账号不能为空")
            @Size(max = 128, message = "账号最多 128 个字符")
            String account,
            @Size(max = 32, message = "租户最多 32 个字符")
            String tenant) {}

    private record NewAccountName(
            @Pattern(regexp = Validation.SERVICE_ACCOUNT_NAME_REGEX,
                    message = "服务账号名要以 svc_ 开头，后面跟 3 到 40 个小写字母、数字或下划线")
            String account) {}

    private record AccountInput(
            @NotBlank(message = "责任主体类型不能为空")
            @Size(max = 32, message = "责任主体类型最多 32 个字符")
            String ownerType,
            @NotBlank(message = "责任主体不能为空")
            @Size(max = 64, message = "责任主体最多 64 个字符")
            String ownerId,
            @NotBlank(message = "所属部门不能为空")
            @Size(max = 64, message = "所属部门最多 64 个字符")
            String deptId,
            List<String> deptPath,
            @NotBlank(message = "负载类型只能是 ETL（调度作业）、AGENT（智能体）或 SERVING（在线服务）")
            @OneOf(value = {"ETL", "AGENT", "SERVING", "CONSOLE"}, message = "负载类型只能是 ETL（调度作业）、AGENT（智能体）或 SERVING（在线服务）")
            String workload,
            @NotBlank(message = "状态只能是 ACTIVE、DISABLED")
            @OneOf(value = {"ACTIVE", "DISABLED"}, message = "状态只能是 ACTIVE、DISABLED")
            String status)
    {
        AccountInput
        {
            deptPath = deptPath == null ? List.of() : deptPath;
            workload = workload == null ? null : workload.toUpperCase(Locale.ROOT);
            status = status == null ? null : status.toUpperCase(Locale.ROOT);
        }

        Map<String, Object> toRow()
        {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("owner_type", ownerType);
            row.put("owner_id", ownerId);
            row.put("dept_id", deptId);
            row.put("dept_path", Rows.toJsonText(deptPath));
            row.put("workload", workload);
            row.put("status", status);
            return row;
        }
    }

    private record WorkloadOnly(
            @NotBlank(message = "负载类型只能是 ETL（调度作业）、AGENT（智能体）或 SERVING（在线服务）")
            @OneOf(value = {"ETL", "AGENT", "SERVING", "CONSOLE"}, message = "负载类型只能是 ETL（调度作业）、AGENT（智能体）或 SERVING（在线服务）")
            String workload)
    {
        WorkloadOnly
        {
            workload = workload == null ? null : workload.toUpperCase(Locale.ROOT);
        }
    }

    private record MoveInput(
            @NotBlank(message = "目标租户不能为空")
            @Size(max = 32, message = "目标租户最多 32 个字符")
            String tenant) {}

    private record GrantInput(
            @NotBlank(message = "服务账号不能为空")
            @Size(max = 128, message = "服务账号最多 128 个字符")
            String account,
            @NotBlank(message = "数据源不能为空")
            @Size(max = 64, message = "数据源最多 64 个字符")
            String cid) {}

    private record IssueInput(
            @Size(max = 32, message = "验证级别最多 32 个字符")
            @OneOf(value = {"standard", "trusted"}, message = "验证级别只能是 standard、trusted")
            String level,
            @Size(max = 255, message = "备注最多 255 个字符")
            String note) {}

    private record StandardTtlInput(
            @Min(value = MIN_TTL_SECONDS, message = "有效时长（秒）不能小于 " + MIN_TTL_SECONDS)
            @Max(value = MAX_TTL_SECONDS, message = "有效时长（秒）不能大于 " + MAX_TTL_SECONDS)
            Long ttlSeconds) {}

    private record TrustedTtlInput(
            @Min(value = MIN_TTL_SECONDS, message = "受信 token 的有效时长（秒）不能小于 " + MIN_TTL_SECONDS)
            @Max(value = MAX_TRUSTED_TTL_SECONDS, message = "受信 token 的有效时长（秒）不能大于 " + MAX_TRUSTED_TTL_SECONDS)
            Long ttlSeconds) {}

    private final Jdbi jdbi;
    private final AuditLog audit;
    private final ServiceTokenService tokens;

    public ServiceAccountHandler(Jdbi jdbi, AuditLog audit, ServiceTokenService tokens)
    {
        this.jdbi = jdbi;
        this.audit = audit;
        this.tokens = tokens;
    }

    public void register(Router router, Restorers restorers)
    {
        router.get("/api/v1/service-accounts", ADMIN, this::list)
                .post("/api/v1/service-accounts", ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> create(h, req.user(), body));
                })
                .put("/api/v1/service-accounts", ADMIN, req -> {
                    JsonNode body = req.json();
                    return jdbi.inTransaction(h -> update(h, req.user(), body));
                })
                .post("/api/v1/service-accounts/{account}/move", PLATFORM_ADMIN, req -> {
                    String to = Validation.bind(req.json(), MoveInput.class).tenant();
                    return jdbi.inTransaction(h -> move(h, req.user(), req.path("account"), to));
                })
                .get("/api/v1/service-accounts/{account}/tokens", ADMIN, this::listTokens)
                .post("/api/v1/service-accounts/{account}/tokens", ADMIN, this::issue)
                .post("/api/v1/tokens/{jti}/revoke", ADMIN, this::revoke)
                .get("/api/v1/serving-grants", PLATFORM_ADMIN, this::listGrants)
                .post("/api/v1/serving-grants", PLATFORM_ADMIN, req -> {
                    GrantInput in = Validation.bind(req.json(), GrantInput.class);
                    return jdbi.inTransaction(h -> grant(h, req.user(), in.account(), in.cid()));
                })
                .delete("/api/v1/serving-grants", PLATFORM_ADMIN, this::ungrant);
        // An account has no delete (it is disabled instead), so only changes can be undone.
        restorers.register(TARGET, Set.of("UPDATE"), this::restore);
        restorers.registerPlatform(GRANT_TARGET, Set.of("CREATE", "DELETE"), this::restoreGrant);
    }

    // ------------------------------------------------------------------ accounts

    /** {@code ?tenant=}: the accounts of the tenants the caller may see. */
    private Object list(Request req)
    {
        ConsoleUser user = req.user();
        String only = user.listFilter(req.query("tenant"));
        return jdbi.withHandle(h -> Map.of("serviceAccounts", h.createQuery("""
                        SELECT sa.*,
                               (SELECT COUNT(*) FROM uqp_sa_token t
                                 WHERE t.account = sa.account AND t.revoked_at IS NULL AND t.expires_at > (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC')) AS active_tokens
                        FROM uqp_service_account sa ORDER BY sa.account
                        """)
                .mapToMap()
                .list()
                .stream()
                .filter(row -> visible(user, row) && (only == null || only.equals(Rows.text(row.get("tenant")))))
                .map(ServiceAccountHandler::json)
                .toList()));
    }

    /** The console's own account is the platform's; every other account is seen by its tenant's admins. */
    private static boolean visible(ConsoleUser user, Map<String, Object> row)
    {
        if (ServiceTokenService.CONSOLE_ACCOUNT.equals(row.get("account"))) {
            return user.platformAdmin();
        }
        return user.canSee(Rows.text(row.get("tenant")));
    }

    static Map<String, Object> json(Map<String, Object> row)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("account", row.get("account"));
        m.put("tenant", Rows.text(row.get("tenant")));
        m.put("ownerType", row.get("owner_type"));
        m.put("ownerId", row.get("owner_id"));
        m.put("deptId", row.get("dept_id"));
        m.put("deptPath", Rows.stringList(row.get("dept_path")));
        m.put("workload", row.get("workload"));
        m.put("status", row.get("status"));
        m.put("createdAt", Rows.instant(row.get("created_at")));
        if (row.containsKey("active_tokens")) {
            m.put("activeTokens", Rows.longOrNull(row.get("active_tokens")));
        }
        return m;
    }

    private static Map<String, Object> defaults()
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ownerType", "APP");
        m.put("ownerId", "local");
        m.put("deptId", "D_DATA");
        m.put("deptPath", List.of("D0", "D_DATA"));
        m.put("workload", "ETL");
        m.put("status", "ACTIVE");
        return m;
    }

    /**
     * ETL, AGENT or SERVING, upper-cased. CONSOLE also parses, only so that svc_uqp_console's own value can be sent back
     * unchanged; {@link #checkWorkload} refuses it for any other account.
     */
    static String parseWorkload(JsonNode v)
    {
        ObjectNode wrapper = io.uqp.console.http.Json.MAPPER.createObjectNode();
        if (v != null) {
            wrapper.set("workload", v);
        }
        return Validation.bind(wrapper, WorkloadOnly.class).workload();
    }

    /** CONSOLE is svc_uqp_console's own workload; no other account may take it. */
    static void checkWorkload(String account, JsonNode body, Map<String, Object> row)
    {
        if (body.has("workload") && CONSOLE_WORKLOAD.equals(row.get("workload")) && !ServiceTokenService.CONSOLE_ACCOUNT.equals(account)) {
            throw ApiException.invalid("workload", "负载类型只能是 ETL（调度作业）、AGENT（智能体）或 SERVING（在线服务）；CONSOLE 只给控制台自己的账号用");
        }
    }

    /** Registers an account in the tenant the body names; that tenant must have a default resource group. */
    Map<String, Object> create(Handle h, ConsoleUser user, JsonNode body)
    {
        KeyInput key = Validation.bind(body, KeyInput.class);
        String account = key.account();
        String tenant = user.tenantForCreate(key.tenant());
        if (!Tenants.lock(h, tenant)) {
            throw ApiException.invalid("tenant", "租户 " + tenant + " 不存在");
        }
        if (find(h, account).isPresent()) {
            throw new ApiException(409, "NAME_TAKEN", "服务账号 " + account + " 已经登记过了（账号全平台唯一），请换一个名字，或直接修改它", "account", Map.of());
        }
        Validation.validate(new NewAccountName(account));
        Tenants.requireDefaultGroup(h, tenant, "tenant");
        AccountInput in = Validation.merge(body, defaults(), AccountInput.class);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("account", account);
        row.put("tenant", tenant);
        row.putAll(in.toRow());
        checkWorkload(account, body, row);
        Sql.insert(h, "uqp_service_account", row);
        Map<String, Object> after = json(row);
        after.remove("createdAt");
        audit.recordFor(h, tenant, user.account(), "CREATE", TARGET, account, AuditLog.change(null, after));
        return Map.of("status", "ok", "account", account, "tenant", tenant);
    }

    /** Changes an account in the tenant it belongs to now (404 when it is not registered). */
    Map<String, Object> update(Handle h, ConsoleUser user, JsonNode body)
    {
        KeyInput key = Validation.bind(body, KeyInput.class);
        String account = key.account();
        Map<String, Object> current = find(h, account)
                .orElseThrow(() -> ApiException.notFound("服务账号 " + account + " 还没登记；登记新账号请用「新建」"));
        String tenant = Rows.text(current.get("tenant"));
        if (ServiceTokenService.CONSOLE_ACCOUNT.equals(account)) {
            user.requirePlatformAdmin("修改控制台自己的账号");
        }
        user.requireStored(tenant, key.tenant());
        AccountInput in = Validation.merge(body, json(current), AccountInput.class);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("account", account);
        row.putAll(in.toRow());
        checkWorkload(account, body, row);
        if (ServiceTokenService.CONSOLE_ACCOUNT.equals(account)) {
            protectConsoleAccount(current, row);
        }
        Sql.update(h, "uqp_service_account", row, Set.of("account"));
        row.put("tenant", tenant);
        audit.recordFor(h, tenant, user.account(), "UPDATE", TARGET, account, AuditLog.change(withoutCreatedAt(current), withoutCreatedAt(row)));
        return Map.of("status", "ok", "account", account, "tenant", tenant);
    }

    /**
     * Platform admins move an account to another tenant, which must have a default resource group. Its tokens and the
     * usage counted so far stay as they are.
     */
    Map<String, Object> move(Handle h, ConsoleUser user, String account, String to)
    {
        user.requirePlatformAdmin("把服务账号迁到别的租户");
        Map<String, Object> current = find(h, account).orElseThrow(() -> ApiException.notFound("服务账号 " + account + " 不存在"));
        if (ServiceTokenService.CONSOLE_ACCOUNT.equals(account)) {
            throw ApiException.forbidden("PROTECTED", "svc_uqp_console 是控制台自己调用网关用的账号，不属于哪个业务租户，不能迁");
        }
        String from = Rows.text(current.get("tenant"));
        if (to.equals(from)) {
            return Map.of("status", "ok", "account", account, "tenant", to);
        }
        if (!Tenants.lock(h, to)) {
            throw ApiException.invalid("tenant", "租户 " + to + " 不存在");
        }
        Tenants.requireDefaultGroup(h, to, "tenant");
        h.createUpdate("UPDATE uqp_service_account SET tenant = :t WHERE account = :a").bind("t", to).bind("a", account).execute();
        Map<String, Object> after = new LinkedHashMap<>(current);
        after.put("tenant", to);
        audit.recordFor(h, to, user.account(), "UPDATE", TARGET, account, AuditLog.change(withoutCreatedAt(current), withoutCreatedAt(after)));
        return Map.of("status", "ok", "account", account, "tenant", to);
    }

    /** Back to an earlier value through the normal paths; a value in another tenant moves the account back first. */
    void restore(Handle h, ConsoleUser user, String account, JsonNode value)
    {
        Map<String, Object> current = find(h, account)
                .orElseThrow(() -> ApiException.conflict("NOT_RESTORABLE", "服务账号 " + account + " 已经不存在了"));
        String tenant = Rows.text(current.get("tenant"));
        String wanted = value.path("tenant").asText(tenant);
        if (!wanted.equals(tenant)) {
            move(h, user, account, wanted);
        }
        ObjectNode body = value.deepCopy();
        body.remove("activeTokens");
        body.put("account", account);
        update(h, user, body);
    }

    private static Optional<Map<String, Object>> find(Handle h, String account)
    {
        return h.createQuery("SELECT * FROM uqp_service_account WHERE account = :a FOR UPDATE")
                .bind("a", account)
                .mapToMap()
                .findOne();
    }

    /** created_at is set by the database, so it is left out of both sides of a change. */
    private static Map<String, Object> withoutCreatedAt(Map<String, Object> row)
    {
        Map<String, Object> m = json(row);
        m.remove("createdAt");
        m.remove("activeTokens");
        return m;
    }

    /** The account's tenant, which the caller must administer; svc_uqp_console is the platform's own. */
    private static String tenantOfAccount(Handle h, ConsoleUser user, String account)
    {
        String tenant = Tenants.tenantOfServiceAccount(h, account)
                .orElseThrow(() -> ApiException.notFound("服务账号 " + account + " 不存在"));
        if (ServiceTokenService.CONSOLE_ACCOUNT.equals(account)) {
            user.requirePlatformAdmin("管理控制台自己的账号");
        }
        user.requireTenant(tenant);
        return tenant;
    }

    /** The console signs its gateway calls as svc_uqp_console; disabling it or changing its workload breaks them. */
    private static void protectConsoleAccount(Map<String, Object> current, Map<String, Object> next)
    {
        if (!"ACTIVE".equalsIgnoreCase(Objects.toString(next.get("status"), ""))) {
            throw ApiException.forbidden("PROTECTED", "svc_uqp_console 是控制台自己调用网关用的账号，不能停用");
        }
        String before = current == null ? "CONSOLE" : Objects.toString(current.get("workload"), "").trim().toUpperCase(Locale.ROOT);
        String after = Objects.toString(next.get("workload"), "").trim().toUpperCase(Locale.ROOT);
        if (!before.equals(after)) {
            throw ApiException.forbidden("PROTECTED", "svc_uqp_console 是控制台自己调用网关用的账号，不能改它的负载类型");
        }
    }

    // ------------------------------------------------------------------ tokens

    private Object listTokens(Request req)
    {
        String account = req.path("account");
        return jdbi.withHandle(h -> {
            tenantOfAccount(h, req.user(), account);
            return Map.of("tokens", h.createQuery("""
                            SELECT jti, level, issued_at, expires_at, revoked_at, note,
                                   CASE WHEN revoked_at IS NOT NULL THEN 'REVOKED'
                                        WHEN expires_at <= (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') THEN 'EXPIRED'
                                        ELSE 'ACTIVE' END AS state
                            FROM uqp_sa_token WHERE account = :a ORDER BY issued_at DESC, jti
                            """)
                    .bind("a", account)
                    .mapToMap()
                    .map(row -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("jti", row.get("jti"));
                        m.put("level", row.get("level"));
                        m.put("issuedAt", Rows.instant(row.get("issued_at")));
                        m.put("expiresAt", Rows.instant(row.get("expires_at")));
                        m.put("revokedAt", Rows.instant(row.get("revoked_at")));
                        m.put("note", row.get("note"));
                        m.put("state", row.get("state"));
                        return m;
                    })
                    .list());
        });
    }

    /** Tenant admins issue standard tokens only; trusted ones skip the network check and stay with platform admins. */
    private Object issue(Request req)
            throws IOException
    {
        String account = req.path("account");
        if (ServiceTokenService.CONSOLE_ACCOUNT.equals(account)) {
            // A token for this account can call the gateway's management endpoints; the console signs its own, short-lived.
            throw ApiException.forbidden("PROTECTED", "svc_uqp_console 是控制台自己调用网关用的账号，不对外签发 token");
        }
        JsonNode body = req.json();
        IssueInput in = Validation.bind(body, IssueInput.class);
        String level = in.level() == null ? "standard" : in.level().toLowerCase(Locale.ROOT);
        ConsoleUser user = req.user();
        user.requireTokenLevel(level);
        long ttlSeconds = tokenTtl(level, body.get("ttlSeconds"));
        String note = in.note();
        return jdbi.inTransaction(h -> {
            String tenant = tenantOfAccount(h, user, account);
            Map<String, Object> sa = h.createQuery("SELECT workload, status FROM uqp_service_account WHERE account = :a FOR UPDATE")
                    .bind("a", account)
                    .mapToMap()
                    .one();
            if (!"ACTIVE".equalsIgnoreCase(Objects.toString(sa.get("status"), ""))) {
                throw ApiException.conflict("ACCOUNT_DISABLED", "服务账号 " + account + " 已停用，先启用再签发 token");
            }
            String workload = Objects.toString(sa.get("workload"), "").trim().toUpperCase(Locale.ROOT);
            ServiceTokenService.IssuedToken issued = tokens.issue(h, account, workload, level, ttlSeconds, note);
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("account", account);
            detail.put("level", level);
            detail.put("ttlSeconds", ttlSeconds);
            detail.put("expiresAt", issued.expiresAt());
            detail.put("note", note);
            audit.recordFor(h, tenant, user.account(), "ISSUE", "token", issued.jti(), detail);
            return issued;
        });
    }

    /**
     * A standard token lives 1 minute to 1 year (default 1 year). A trusted token skips the source-network check, so it
     * is short-lived: at most 7 days, which is also its default.
     */
    static long tokenTtl(String level, JsonNode ttlSeconds)
    {
        boolean trusted = "trusted".equals(level);
        ObjectNode wrapper = io.uqp.console.http.Json.MAPPER.createObjectNode();
        if (ttlSeconds != null) {
            wrapper.set("ttlSeconds", ttlSeconds);
        }
        Long ttl = trusted
                ? Validation.bind(wrapper, TrustedTtlInput.class).ttlSeconds()
                : Validation.bind(wrapper, StandardTtlInput.class).ttlSeconds();
        return ttl != null ? ttl : trusted ? MAX_TRUSTED_TTL_SECONDS : DEFAULT_TTL_SECONDS;
    }

    private Object revoke(Request req)
    {
        String jti = req.path("jti");
        ConsoleUser user = req.user();
        boolean revoked = jdbi.inTransaction(h -> {
            String account = h.createQuery("SELECT account FROM uqp_sa_token WHERE jti = :jti")
                    .bind("jti", jti)
                    .mapTo(String.class)
                    .findOne()
                    .orElse(null);
            if (account == null) {
                return false;
            }
            String tenant = Tenants.tenantOfServiceAccount(h, account).orElse(null);
            if (tenant != null) {
                user.requireTenant(tenant);
            }
            else {
                user.requirePlatformAdmin("吊销已不存在的服务账号的 token");
            }
            boolean done = tokens.revoke(h, jti);
            if (done) {
                audit.recordFor(h, tenant, user.account(), "REVOKE", "token", jti, Map.of("account", account));
            }
            return done;
        });
        if (!revoked) {
            // revoked/jti kept in the body: scripts written against the first version read them.
            throw new ApiException(404, "NOT_FOUND", "没有这个 token，或者它已经吊销过了", null, Map.of("revoked", false, "jti", jti));
        }
        return Map.of("revoked", true, "jti", jti);
    }

    // ------------------------------------------------------------------ website grants

    private Object listGrants(Request req)
    {
        return jdbi.withHandle(h -> Map.of("grants",
                h.createQuery("SELECT account, cid, created_at FROM uqp_serving_grant ORDER BY account, cid")
                        .mapToMap()
                        .map(Rows::camelize)
                        .list()));
    }

    Map<String, Object> grant(Handle h, ConsoleUser user, String account, String cid)
    {
        user.requirePlatformAdmin("设置在线服务账号能查的数据源");
        String workload = h.createQuery("SELECT workload FROM uqp_service_account WHERE account = :a")
                .bind("a", account)
                .mapTo(String.class)
                .findOne()
                .orElseThrow(() -> ApiException.invalid("account", "服务账号 " + account + " 不存在"));
        checkGrantable(account, workload);
        if (!Governance.exists(h, "uqp_datasource", "cid", cid)) {
            throw ApiException.invalid("cid", "数据源 " + cid + " 不存在");
        }
        int inserted = h.createUpdate("INSERT INTO uqp_serving_grant (account, cid, created_at) VALUES (:a, :c, CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') ON CONFLICT (account, cid) DO NOTHING")
                .bind("a", account)
                .bind("c", cid)
                .execute();
        if (inserted > 0) {
            audit.record(h, user.account(), "CREATE", GRANT_TARGET, account + "/" + cid, AuditLog.change(null, grantJson(account, cid)));
        }
        return Map.of("status", "ok", "account", account, "cid", cid);
    }

    private static Map<String, Object> grantJson(String account, String cid)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("account", account);
        m.put("cid", cid);
        return m;
    }

    /** The website entry admits only SERVING accounts, so a grant for any other account would never be used. */
    static void checkGrantable(String account, String workload)
    {
        if (!"SERVING".equalsIgnoreCase(workload == null ? "" : workload.trim())) {
            throw ApiException.invalid("account", "只有负载类型是 SERVING（在线服务）的服务账号能走在线入口；先把 " + account + " 的负载类型改成在线服务");
        }
    }

    private Object ungrant(Request req)
    {
        String account = req.query("account");
        String cid = req.query("cid");
        if (account == null) {
            throw ApiException.invalid("account", "请指明服务账号");
        }
        if (cid == null) {
            throw ApiException.invalid("cid", "请指明数据源");
        }
        return jdbi.inTransaction(h -> ungrant(h, req.user(), account, cid));
    }

    Map<String, Object> ungrant(Handle h, ConsoleUser user, String account, String cid)
    {
        user.requirePlatformAdmin("设置在线服务账号能查的数据源");
        int deleted = h.createUpdate("DELETE FROM uqp_serving_grant WHERE account = :a AND cid = :c")
                .bind("a", account)
                .bind("c", cid)
                .execute();
        if (deleted == 0) {
            throw ApiException.notFound("服务账号 " + account + " 本来就不能通过在线入口查数据源 " + cid);
        }
        audit.record(h, user.account(), "DELETE", GRANT_TARGET, account + "/" + cid, AuditLog.change(grantJson(account, cid), null));
        return Map.of("status", "ok", "account", account, "cid", cid);
    }

    /** {@code account/cid}: grant again, or take the grant away. */
    void restoreGrant(Handle h, ConsoleUser user, String targetId, JsonNode value)
    {
        int slash = targetId.lastIndexOf('/');
        if (slash < 1) {
            throw ApiException.conflict("NOT_RESTORABLE", "这条记录的编号看不懂：" + targetId);
        }
        String account = targetId.substring(0, slash);
        String cid = targetId.substring(slash + 1);
        boolean granted = h.createQuery("SELECT 1 FROM uqp_serving_grant WHERE account = :a AND cid = :c")
                .bind("a", account).bind("c", cid).mapTo(Integer.class).findOne().isPresent();
        if (value == null && granted) {
            ungrant(h, user, account, cid);
        }
        else if (value != null && !granted) {
            grant(h, user, account, cid);
        }
    }
}
