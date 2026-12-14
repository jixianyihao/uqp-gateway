package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.support.RouteSupport;
import org.jdbi.v3.core.Jdbi;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static io.uqp.workspace.support.StoreSupport.*;

/**
 * Tenant-isolated OAuth2.0 Principal Registry (Users + Service Principals).
 * Persists OAuth2.0 {@code iss}/{@code sub}/{@code client_id} identities for audit traceability,
 * approval binding, and offboarding ownership transfer.
 */
public final class PrincipalStore
{
    public static final String KIND_USER = "USER";
    public static final String KIND_SERVICE = "SERVICE_PRINCIPAL";
    private static final Set<String> VALID_STATUSES = Set.of("ACTIVE", "SUSPENDED", "OFFBOARDED");

    private final Jdbi jdbi;

    public PrincipalStore(Jdbi jdbi)
    {
        this.jdbi = jdbi;
    }

    public Map<String, Object> upsertUserPrincipal(
            String tenant,
            String oauthIssuer,
            String oauthSub,
            String oauthClientId,
            String account,
            String displayName,
            String email,
            List<String> deptPath)
    {
        String issuer = nonBlank(oauthIssuer, "corp-oidc");
        String sub = nonBlank(oauthSub, account);
        String acct = nonBlank(account, sub);
        String name = nonBlank(displayName, acct);
        String deptJson = WorkspaceJson.write(deptPath == null ? List.of() : deptPath);
        Instant now = Instant.now();
        String newId = newId("prn");

        return jdbi.inTransaction(h -> {
            h.createUpdate("""
                            INSERT INTO ws_principal
                              (id, tenant, kind, oauth_issuer, oauth_sub, oauth_client_id, account, display_name, email, dept_path_json, status, last_login_at, created_at, updated_at)
                            VALUES
                              (:id, :t, 'USER', :iss, :sub, :cid, :acct, :name, :email, :dept, 'ACTIVE', :now, :now, :now)
                            ON CONFLICT (tenant, oauth_issuer, oauth_sub) DO UPDATE SET
                              account = EXCLUDED.account,
                              oauth_client_id = CASE WHEN EXCLUDED.oauth_client_id <> '' THEN EXCLUDED.oauth_client_id ELSE ws_principal.oauth_client_id END,
                              display_name = CASE WHEN EXCLUDED.display_name <> '' THEN EXCLUDED.display_name ELSE ws_principal.display_name END,
                              email = CASE WHEN EXCLUDED.email <> '' THEN EXCLUDED.email ELSE ws_principal.email END,
                              dept_path_json = EXCLUDED.dept_path_json,
                              last_login_at = EXCLUDED.last_login_at,
                              updated_at = EXCLUDED.updated_at
                            """)
                    .bind("id", newId)
                    .bind("t", tenant)
                    .bind("iss", issuer)
                    .bind("sub", sub)
                    .bind("cid", oauthClientId == null ? "" : oauthClientId.trim())
                    .bind("acct", acct)
                    .bind("name", name)
                    .bind("email", email == null ? "" : email.trim())
                    .bind("dept", deptJson)
                    .bind("now", ts(now))
                    .execute();
            return h.createQuery("SELECT * FROM ws_principal WHERE tenant = :t AND oauth_issuer = :iss AND oauth_sub = :sub")
                    .bind("t", tenant).bind("iss", issuer).bind("sub", sub)
                    .mapToMap().map(PrincipalStore::row).one();
        });
    }

    public Map<String, Object> ensureUserPrincipal(AuthenticatedUser user, String defaultIssuer)
    {
        if (user == null) {
            return Map.of();
        }
        String existingId = jdbi.withHandle(h -> h.createQuery("""
                        SELECT id FROM ws_principal
                        WHERE tenant = :t AND kind = 'USER' AND account = :acct
                        ORDER BY updated_at DESC LIMIT 1
                        """)
                .bind("t", user.tenant()).bind("acct", user.account())
                .mapTo(String.class).findOne().orElse(null));
        if (existingId != null) {
            return getPrincipal(user.tenant(), existingId);
        }
        return upsertUserPrincipal(
                user.tenant(),
                nonBlank(defaultIssuer, "corp-oidc"),
                user.account(),
                "",
                user.account(),
                user.account(),
                "",
                user.identity().deptPath());
    }

    public String findPrincipalIdForAccount(String tenant, String account)
    {
        if (tenant == null || account == null || account.isBlank()) {
            return null;
        }
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT id FROM ws_principal
                        WHERE tenant = :t AND account = :acct
                        ORDER BY CASE WHEN kind = 'USER' THEN 0 ELSE 1 END, updated_at DESC
                        LIMIT 1
                        """)
                .bind("t", tenant).bind("acct", account)
                .mapTo(String.class).findOne().orElse(null));
    }

    public void syncConsoleServiceAccounts(String tenant, String defaultIssuer, List<Map<String, Object>> consoleAccounts)
    {
        if (consoleAccounts == null || consoleAccounts.isEmpty()) {
            return;
        }
        String issuer = nonBlank(defaultIssuer, "corp-oidc");
        Instant now = Instant.now();
        jdbi.useTransaction(h -> {
            for (Map<String, Object> sa : consoleAccounts) {
                String account = str(sa.get("account")).trim();
                if (account.isEmpty()) {
                    continue;
                }
                String workload = nonBlank(str(sa.get("workload")), "ETL");
                String rawStatus = nonBlank(str(sa.get("status")), "ACTIVE").toUpperCase(Locale.ROOT);
                String status = "ACTIVE".equals(rawStatus) ? "ACTIVE" : "SUSPENDED";
                String sub = "sp:" + account;
                String displayName = account + " (" + workload + ")";
                h.createUpdate("""
                                INSERT INTO ws_principal
                                  (id, tenant, kind, oauth_issuer, oauth_sub, oauth_client_id, account, display_name, email, dept_path_json, status, created_at, updated_at)
                                VALUES
                                  (:id, :t, 'SERVICE_PRINCIPAL', :iss, :sub, :cid, :acct, :name, '', '[]', :st, :now, :now)
                                ON CONFLICT (tenant, oauth_issuer, oauth_sub) DO UPDATE SET
                                  status = EXCLUDED.status,
                                  updated_at = EXCLUDED.updated_at
                                """)
                        .bind("id", newId("sp"))
                        .bind("t", tenant)
                        .bind("iss", issuer)
                        .bind("sub", sub)
                        .bind("cid", account)
                        .bind("acct", account)
                        .bind("name", displayName)
                        .bind("st", status)
                        .bind("now", ts(now))
                        .execute();
            }
        });
    }

    public List<Map<String, Object>> listPrincipals(String tenant, String kindFilter)
    {
        String normalizedKind = kindFilter == null ? "" : kindFilter.trim().toUpperCase(Locale.ROOT);
        return jdbi.withHandle(h -> {
            if (!normalizedKind.isEmpty() && (KIND_USER.equals(normalizedKind) || KIND_SERVICE.equals(normalizedKind))) {
                return h.createQuery("""
                                SELECT p.*, o.account AS owner_account, o.display_name AS owner_display_name
                                FROM ws_principal p
                                LEFT JOIN ws_principal o ON o.id = p.owner_principal_id AND o.tenant = p.tenant
                                WHERE p.tenant = :t AND p.kind = :kind
                                ORDER BY p.updated_at DESC, p.id DESC
                                """)
                        .bind("t", tenant).bind("kind", normalizedKind)
                        .mapToMap().map(PrincipalStore::row).list();
            }
            return h.createQuery("""
                            SELECT p.*, o.account AS owner_account, o.display_name AS owner_display_name
                            FROM ws_principal p
                            LEFT JOIN ws_principal o ON o.id = p.owner_principal_id AND o.tenant = p.tenant
                            WHERE p.tenant = :t
                            ORDER BY CASE WHEN p.kind = 'SERVICE_PRINCIPAL' THEN 0 ELSE 1 END, p.updated_at DESC, p.id DESC
                            """)
                    .bind("t", tenant)
                    .mapToMap().map(PrincipalStore::row).list();
        });
    }

    public Map<String, Object> getPrincipal(String tenant, String id)
    {
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT p.*, o.account AS owner_account, o.display_name AS owner_display_name
                        FROM ws_principal p
                        LEFT JOIN ws_principal o ON o.id = p.owner_principal_id AND o.tenant = p.tenant
                        WHERE p.tenant = :t AND p.id = :id
                        """)
                .bind("t", tenant).bind("id", id)
                .mapToMap().findOne().map(PrincipalStore::row)
                .orElseThrow(() -> WorkspaceApiException.notFound("账号主体不存在或不属于当前租户")));
    }

    public Map<String, Object> requireActiveServicePrincipal(String tenant, String id)
    {
        if (id == null || id.isBlank()) {
            throw WorkspaceApiException.badRequest("SERVICE_PRINCIPAL_REQUIRED", "生产发布必须绑定有效的 OAuth2.0 服务主体");
        }
        Map<String, Object> p = getPrincipal(tenant, id.trim());
        if (!KIND_SERVICE.equals(p.get("kind"))) {
            throw WorkspaceApiException.badRequest("INVALID_SERVICE_PRINCIPAL", "指定主体不是 OAuth2.0 服务主体（SERVICE_PRINCIPAL）");
        }
        if (!"ACTIVE".equals(p.get("status"))) {
            throw WorkspaceApiException.forbidden("SERVICE_PRINCIPAL_INACTIVE", "绑定的 OAuth2.0 服务主体当前处于停用或挂起状态");
        }
        return p;
    }

    public Map<String, Object> createServicePrincipal(AuthenticatedUser admin, String defaultIssuer, JsonNode body)
    {
        if (!RouteSupport.isTenantAdmin(admin)) {
            throw WorkspaceApiException.forbidden("PRINCIPAL_ADMIN_REQUIRED", "仅平台或本租户管理员可登记 OAuth2.0 服务主体");
        }
        String clientId = requireName(body.path("oauthClientId").asText(""), "OAuth2 client_id");
        String account = nonBlank(body.path("account").asText("").trim(), clientId);
        String displayName = nonBlank(body.path("displayName").asText("").trim(), account);
        String issuer = nonBlank(body.path("oauthIssuer").asText("").trim(), nonBlank(defaultIssuer, "corp-oidc"));
        String sub = nonBlank(body.path("oauthSub").asText("").trim(), "sp:" + clientId);
        String ownerPrincipalId = body.path("ownerPrincipalId").asText("").trim();
        if (ownerPrincipalId.isEmpty()) {
            ownerPrincipalId = str(ensureUserPrincipal(admin, issuer).get("id"));
        }
        else {
            Map<String, Object> owner = getPrincipal(admin.tenant(), ownerPrincipalId);
            if (!KIND_USER.equals(owner.get("kind")) || !"ACTIVE".equals(owner.get("status"))) {
                throw WorkspaceApiException.badRequest("INVALID_OWNER_PRINCIPAL", "服务主体责任人必须是同租户在职个人主体");
            }
        }
        String id = newId("sp");
        Instant now = Instant.now();
        String finalOwnerId = ownerPrincipalId;
        jdbi.useHandle(h -> {
            int dup = h.createQuery("SELECT COUNT(*) FROM ws_principal WHERE tenant = :t AND oauth_issuer = :iss AND oauth_sub = :sub")
                    .bind("t", admin.tenant()).bind("iss", issuer).bind("sub", sub)
                    .mapTo(Integer.class).one();
            if (dup > 0) {
                throw new WorkspaceApiException(409, "PRINCIPAL_ALREADY_EXISTS", "同租户下该 OAuth2.0 服务主体已存在：" + clientId);
            }
            h.createUpdate("""
                            INSERT INTO ws_principal
                              (id, tenant, kind, oauth_issuer, oauth_sub, oauth_client_id, account, display_name, email, dept_path_json, owner_principal_id, status, created_at, updated_at)
                            VALUES
                              (:id, :t, 'SERVICE_PRINCIPAL', :iss, :sub, :cid, :acct, :name, :email, '[]', :ownerId, 'ACTIVE', :now, :now)
                            """)
                    .bind("id", id)
                    .bind("t", admin.tenant())
                    .bind("iss", issuer)
                    .bind("sub", sub)
                    .bind("cid", clientId)
                    .bind("acct", account)
                    .bind("name", displayName)
                    .bind("email", body.path("email").asText("").trim())
                    .bind("ownerId", finalOwnerId)
                    .bind("now", ts(now))
                    .execute();
        });
        return getPrincipal(admin.tenant(), id);
    }

    public Map<String, Object> transferOwner(AuthenticatedUser admin, String id, String newOwnerPrincipalId)
    {
        if (!RouteSupport.isTenantAdmin(admin)) {
            throw WorkspaceApiException.forbidden("PRINCIPAL_ADMIN_REQUIRED", "仅平台或本租户管理员可交接服务主体责任人");
        }
        Map<String, Object> target = getPrincipal(admin.tenant(), id);
        if (!KIND_SERVICE.equals(target.get("kind"))) {
            throw WorkspaceApiException.badRequest("INVALID_PRINCIPAL_KIND", "仅服务主体支持责任人交接");
        }
        Map<String, Object> newOwner = getPrincipal(admin.tenant(), requireName(newOwnerPrincipalId, "新责任人主体 ID"));
        if (!KIND_USER.equals(newOwner.get("kind")) || !"ACTIVE".equals(newOwner.get("status"))) {
            throw WorkspaceApiException.badRequest("INVALID_OWNER_PRINCIPAL", "新责任人必须是同租户在职个人主体");
        }
        jdbi.useHandle(h -> h.createUpdate("""
                        UPDATE ws_principal SET owner_principal_id = :ownerId, updated_at = :now
                        WHERE tenant = :t AND id = :id
                        """)
                .bind("ownerId", newOwner.get("id")).bind("now", ts(Instant.now()))
                .bind("t", admin.tenant()).bind("id", id).execute());
        return getPrincipal(admin.tenant(), id);
    }

    public Map<String, Object> updateStatus(AuthenticatedUser admin, String id, String rawStatus)
    {
        if (!RouteSupport.isTenantAdmin(admin)) {
            throw WorkspaceApiException.forbidden("PRINCIPAL_ADMIN_REQUIRED", "仅平台或本租户管理员可变更主体状态");
        }
        String status = rawStatus == null ? "" : rawStatus.trim().toUpperCase(Locale.ROOT);
        if (!VALID_STATUSES.contains(status)) {
            throw WorkspaceApiException.badRequest("INVALID_STATUS", "主体状态仅支持 ACTIVE / SUSPENDED / OFFBOARDED");
        }
        getPrincipal(admin.tenant(), id);
        jdbi.useHandle(h -> h.createUpdate("UPDATE ws_principal SET status = :st, updated_at = :now WHERE tenant = :t AND id = :id")
                .bind("st", status).bind("now", ts(Instant.now()))
                .bind("t", admin.tenant()).bind("id", id).execute());
        return getPrincipal(admin.tenant(), id);
    }

    private static Map<String, Object> row(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("tenantId", r.get("tenant"));
        m.put("kind", str(r.get("kind")));
        m.put("oauthIssuer", str(r.get("oauth_issuer")));
        m.put("oauthSub", str(r.get("oauth_sub")));
        m.put("oauthClientId", str(r.get("oauth_client_id")));
        m.put("account", str(r.get("account")));
        m.put("displayName", str(r.get("display_name")));
        m.put("email", str(r.get("email")));
        m.put("deptPath", parseJsonOr(r.get("dept_path_json"), List.of()));
        m.put("ownerPrincipalId", r.get("owner_principal_id"));
        m.put("ownerAccount", r.get("owner_account"));
        m.put("ownerDisplayName", r.get("owner_display_name"));
        m.put("status", str(r.get("status")));
        m.put("lastLoginAt", toInstant(r.get("last_login_at")));
        m.put("createdAt", toInstant(r.get("created_at")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }
}
