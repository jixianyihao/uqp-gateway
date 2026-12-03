package io.uqp.console.tenant;

import org.jdbi.v3.core.Handle;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The console's copy of the gateway's tenant choice (LLD 11.2), used by 试算 and the tenant pages. It must give the
 * same answer as the gateway: a service account takes its own tenant; a person takes his PERSON mapping, else the
 * deepest department on deptPath that has a DEPT mapping; everyone else is {@code public}.
 */
public final class TenantResolver
{
    /** uqp_tenant_member and the service accounts' tenant column, as one read. */
    public record Snapshot(Map<String, String> persons, Map<String, String> depts, Map<String, String> serviceAccounts)
    {
        public Snapshot
        {
            persons = Map.copyOf(persons);
            depts = Map.copyOf(depts);
            serviceAccounts = Map.copyOf(serviceAccounts);
        }
    }

    private TenantResolver() {}

    public static Snapshot load(Handle h)
    {
        Map<String, String> persons = new HashMap<>();
        Map<String, String> depts = new HashMap<>();
        h.createQuery("SELECT kind, value, tenant FROM uqp_tenant_member").mapToMap().forEach(row -> {
            String kind = String.valueOf(row.get("kind")).trim().toUpperCase(Locale.ROOT);
            String value = String.valueOf(row.get("value")).trim();
            String tenant = String.valueOf(row.get("tenant")).trim();
            if ("PERSON".equals(kind)) {
                persons.put(value, tenant);
            }
            else if ("DEPT".equals(kind)) {
                depts.put(value, tenant);
            }
        });
        Map<String, String> services = new HashMap<>();
        h.createQuery("SELECT account, tenant FROM uqp_service_account").mapToMap()
                .forEach(row -> services.put(String.valueOf(row.get("account")), String.valueOf(row.get("tenant"))));
        return new Snapshot(persons, depts, services);
    }

    /**
     * @param deptPath departments from the top down to the person's own (the gateway's EnterpriseIdentity order)
     */
    public static String resolve(Snapshot snapshot, String account, boolean serviceAccount, List<String> deptPath)
    {
        if (serviceAccount) {
            return snapshot.serviceAccounts().getOrDefault(account, Tenants.PUBLIC);
        }
        String person = snapshot.persons().get(account);
        if (person != null) {
            return person;
        }
        List<String> path = deptPath == null ? List.of() : deptPath;
        for (int i = path.size() - 1; i >= 0; i--) {
            String dept = path.get(i) == null ? null : snapshot.depts().get(path.get(i).trim());
            if (dept != null) {
                return dept;
            }
        }
        return Tenants.PUBLIC;
    }
}
