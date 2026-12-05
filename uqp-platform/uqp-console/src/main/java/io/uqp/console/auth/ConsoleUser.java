package io.uqp.console.auth;

import io.uqp.console.http.ApiException;
import io.uqp.console.tenant.Tenants;

import java.util.Set;
import java.util.stream.Collectors;

/**
 * Who is calling the management API, as read on this request (LLD 11.4). Platform admins (UQP_CONSOLE_ADMINS) see and
 * change everything; a tenant admin only the tenants uqp_tenant_admin lists for him now (never the platform-owned
 * {@code public} tenant), so a removed admin loses access at once. The console keeps no "current tenant": lists and
 * creates name the tenant in the request, updates and deletes take the tenant of the stored row, and every write checks
 * that the caller administers that tenant.
 *
 * @param tenants the tenants he administers now (empty for a platform admin, who needs none)
 */
public record ConsoleUser(String account, boolean platformAdmin, Set<String> tenants)
{
    public ConsoleUser
    {
        if (tenants == null) {
            tenants = Set.of();
        }
        else if (platformAdmin) {
            tenants = Set.copyOf(tenants);
        }
        else {
            tenants = tenants.stream()
                    .filter(t -> t != null && !Tenants.PUBLIC.equals(t))
                    .collect(Collectors.toUnmodifiableSet());
        }
    }

    /** May use the console at all: a platform admin, or the admin of at least one tenant right now. */
    public boolean hasRole()
    {
        return platformAdmin || !tenants.isEmpty();
    }

    /** Platform admins see every tenant; a tenant admin sees only his own non-public tenants. */
    public boolean canSee(String tenant)
    {
        return platformAdmin || (tenant != null && !Tenants.PUBLIC.equals(tenant) && tenants.contains(tenant));
    }

    public void requirePlatformAdmin(String what)
    {
        if (!platformAdmin) {
            throw ApiException.forbidden("PLATFORM_ADMIN_ONLY", what + "只有平台管理员能做");
        }
    }

    /** The caller must administer this tenant (platform admins administer all). */
    public void requireTenant(String tenant)
    {
        if (!canSee(tenant)) {
            throw ApiException.forbidden("NOT_YOUR_TENANT", tenant == null
                    ? "这条内容不属于任何租户，只有平台管理员能处理"
                    : "你不是租户 " + tenant + " 的管理员，不能看或改它的内容");
        }
    }

    /**
     * The tenant a new row goes to: the one the request names, which the caller must administer.
     *
     * @param named the tenant in the request (body or parameter), may be null
     */
    public String tenantForCreate(String named)
    {
        String t = named == null ? null : named.trim();
        if (t == null || t.isEmpty()) {
            throw ApiException.invalid("tenant", "请选择租户");
        }
        requireTenant(t);
        return t;
    }

    /**
     * An existing row is changed in the tenant it belongs to now; the caller must administer it. A request that names
     * another tenant is refused: moving a row between tenants is its own operation.
     *
     * @param stored the row's tenant now
     * @param named the tenant the request names, or null
     */
    public void requireStored(String stored, String named)
    {
        requireTenant(stored);
        if (named != null && !named.isBlank() && !named.trim().equals(stored)) {
            throw ApiException.invalid("tenant", "这条内容属于租户 " + stored + "；修改时不能换租户。要换，请平台管理员用「迁到别的租户」");
        }
    }

    /** A list filter: null lists everything the caller can see; a named tenant must be one he administers. */
    public String listFilter(String named)
    {
        if (named == null || named.isBlank()) {
            return null;
        }
        requireTenant(named.trim());
        return named.trim();
    }

    /** Tenant admins issue only standard tokens; trusted ones skip the network check and stay with platform admins. */
    public void requireTokenLevel(String level)
    {
        if (!platformAdmin && !"standard".equals(level)) {
            throw ApiException.forbidden("STANDARD_ONLY", "租户管理员只能签发普通（standard）token；受信 token 请找平台管理员");
        }
    }
}
