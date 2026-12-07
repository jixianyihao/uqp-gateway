package io.uqp.console.auth;

import io.uqp.console.tenant.Tenants;
import org.jdbi.v3.core.Jdbi;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Reads what a signed-in account may do, on every request: platform admins come from UQP_CONSOLE_ADMINS, tenant admins
 * from uqp_tenant_admin as it is now. Internal tokens never become console users.
 */
public final class ConsoleUsers
{
    private final Jdbi jdbi;
    private final Predicate<String> platformAdmins;

    public ConsoleUsers(Jdbi jdbi, Predicate<String> platformAdmins)
    {
        this.jdbi = jdbi;
        this.platformAdmins = platformAdmins;
    }

    public ConsoleUser of(String account)
    {
        if (account != null && platformAdmins.test(account)) {
            return new ConsoleUser(account, true, Set.of());
        }
        return new ConsoleUser(account, false, jdbi.withHandle(h -> Tenants.administered(h, account)));
    }

    /** {@code [{id, name}]} of the tenants the user may see: all for a platform admin, his own for a tenant admin. */
    public List<Map<String, Object>> visibleTenants(ConsoleUser user)
    {
        if (jdbi == null) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        jdbi.useHandle(h -> h.createQuery("SELECT id, name FROM uqp_tenant ORDER BY CASE WHEN id = 'public' THEN 0 ELSE 1 END, id")
                .mapToMap()
                .forEach(r -> {
                    String id = String.valueOf(r.get("id"));
                    if (user.canSee(id)) {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("id", id);
                        m.put("name", r.get("name"));
                        out.add(m);
                    }
                }));
        return out;
    }
}
