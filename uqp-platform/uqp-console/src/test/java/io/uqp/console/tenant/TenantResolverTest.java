package io.uqp.console.tenant;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** LLD 11.2: service account, a person named alone, the deepest department, the public tenant. */
class TenantResolverTest
{
    private static final TenantResolver.Snapshot SNAPSHOT = new TenantResolver.Snapshot(
            Map.of("wang", "games"),
            Map.of("D1", "ads", "D12", "search"),
            Map.of("svc_etl_orders", "ads", "svc_web_portal", "public"));

    @Test
    void serviceAccountsTakeTheirOwnTenant()
    {
        assertEquals("ads", TenantResolver.resolve(SNAPSHOT, "svc_etl_orders", true, List.of("D1", "D12")), "departments do not count");
        assertEquals("public", TenantResolver.resolve(SNAPSHOT, "svc_unknown", true, List.of()));
    }

    @Test
    void aPersonNamedAloneWinsOverHisDepartments()
    {
        assertEquals("games", TenantResolver.resolve(SNAPSHOT, "wang", false, List.of("D0", "D1", "D12")));
    }

    @Test
    void whenHrDoesNotKnowThePersonHisOwnMappingStillCounts()
    {
        assertEquals("games", TenantResolver.resolve(SNAPSHOT, "wang", false, List.of()), "named alone: no HR answer needed");
        assertEquals("public", TenantResolver.resolve(SNAPSHOT, "li", false, List.of()), "not named: the public tenant");
    }

    @Test
    void theDeepestDepartmentWithAMappingWins()
    {
        assertEquals("search", TenantResolver.resolve(SNAPSHOT, "li", false, List.of("D0", "D1", "D12")));
        assertEquals("ads", TenantResolver.resolve(SNAPSHOT, "li", false, List.of("D0", "D1", "D13")), "D13 has none, its parent D1 has");
        assertEquals("ads", TenantResolver.resolve(SNAPSHOT, "li", false, List.of("D0", "D1", "D13", "D134")));
    }

    @Test
    void everyoneElseIsPublic()
    {
        assertEquals("public", TenantResolver.resolve(SNAPSHOT, "li", false, List.of("D0", "D2")));
        assertEquals("public", TenantResolver.resolve(SNAPSHOT, "li", false, List.of()), "department unknown");
        assertEquals("public", TenantResolver.resolve(SNAPSHOT, "li", false, null));
    }
}
