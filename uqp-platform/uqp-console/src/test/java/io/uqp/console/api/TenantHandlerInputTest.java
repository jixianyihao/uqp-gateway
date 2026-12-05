package io.uqp.console.api;

import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import io.uqp.console.tenant.Tenants;
import io.uqp.console.tenant.Tenants.Tenant;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** LLD 11.1: what a tenant body may say; the database rules are in TenancyMySqlTest. */
class TenantHandlerInputTest
{
    private static final Tenant BI = new Tenant("bi", "商业智能", 20, 5, List.of("adhoc"), List.of("pool-a"), List.of("li"));

    private static TenantHandler.Input input(String json, Tenant current)
    {
        return TenantHandler.input(Json.tryParse(json), current);
    }

    @Test
    void aNewTenantNamesItsQuotasAndAtLeastOneTrinoForwardingGroup()
    {
        TenantHandler.Input in = input("{\"name\":\"广告\",\"trinoQuota\":10,\"sparkQuota\":0,\"trinoGroups\":[\"adhoc\",\" adhoc \",\"bi\"],"
                + "\"sparkPools\":[],\"admins\":[\"wang\",\"li\"]}", null);
        assertEquals(10, in.trinoQuota());
        assertEquals(0, in.sparkQuota(), "0 is allowed: no business-table query on Spark");
        assertEquals(List.of("adhoc", "bi"), in.trinoGroups(), "trimmed, once each, sorted");
        assertEquals(List.of("li", "wang"), in.admins());

        assertEquals("trinoQuota", assertThrows(ApiException.class, () -> input("{\"name\":\"x\",\"sparkQuota\":1,\"trinoGroups\":[\"adhoc\"]}", null)).field());
        assertEquals("trinoGroups", assertThrows(ApiException.class,
                () -> input("{\"name\":\"x\",\"trinoQuota\":0,\"sparkQuota\":5,\"sparkPools\":[\"pool-a\"]}", null)).field(),
                "a Spark-only tenant still lists one Trino forwarding group");
        assertEquals("name", assertThrows(ApiException.class, () -> input("{\"trinoQuota\":1,\"sparkQuota\":1,\"trinoGroups\":[\"adhoc\"]}", null)).field());
    }

    @Test
    void quotasAreWholeNumbersFromZeroToTheMaximum()
    {
        String base = "{\"name\":\"x\",\"trinoGroups\":[\"adhoc\"],\"sparkQuota\":0,\"trinoQuota\":%s}";
        assertEquals(Tenants.MAX_QUOTA, input(base.formatted(Tenants.MAX_QUOTA), null).trinoQuota());
        for (String bad : List.of("-1", "1.5", "\"many\"", String.valueOf(Tenants.MAX_QUOTA + 1))) {
            assertEquals("trinoQuota", assertThrows(ApiException.class, () -> input(base.formatted(bad), null), bad).field());
        }
    }

    @Test
    void anUpdateKeepsWhatTheBodyLeavesOut()
    {
        TenantHandler.Input in = input("{\"sparkQuota\":8}", BI);
        assertEquals("商业智能", in.name());
        assertEquals(20, in.trinoQuota());
        assertEquals(8, in.sparkQuota());
        assertEquals(List.of("adhoc"), in.trinoGroups());
        assertEquals(List.of("pool-a"), in.sparkPools());
        assertEquals(List.of("li"), in.admins());
        assertEquals(List.of(), input("{\"admins\":[]}", BI).admins(), "an empty list removes every admin");
        assertEquals("trinoGroups", assertThrows(ApiException.class, () -> input("{\"trinoGroups\":[]}", BI)).field());
    }

    @Test
    void namesFollowTheirOwnRules()
    {
        assertEquals("trinoGroups", assertThrows(ApiException.class, () -> input("{\"trinoGroups\":[\"bad group\"]}", BI)).field());
        assertEquals("sparkPools", assertThrows(ApiException.class, () -> input("{\"sparkPools\":[\"Pool_A\"]}", BI)).field());
        assertEquals("admins", assertThrows(ApiException.class, () -> input("{\"admins\":[\"svc_etl\"]}", BI)).field(),
                "tenant admins sign in to the console, service accounts cannot");
        assertEquals("admins", assertThrows(ApiException.class, () -> input("{\"admins\":[\"li wang\"]}", BI)).field());
    }

    @Test
    void membersAreDepartmentsOrPeople()
    {
        TenantHandler.Member dept = TenantHandler.member(Json.tryParse("{\"kind\":\"dept\",\"value\":\"D12\"}"));
        assertEquals("DEPT", dept.kind());
        assertEquals("DEPT/D12", dept.id());
        assertEquals("PERSON", TenantHandler.member(Json.tryParse("{\"kind\":\"PERSON\",\"value\":\"li\"}")).kind());
        assertEquals("kind", assertThrows(ApiException.class, () -> TenantHandler.member(Json.tryParse("{\"kind\":\"TEAM\",\"value\":\"x\"}"))).field());
        assertEquals("value", assertThrows(ApiException.class, () -> TenantHandler.member(Json.tryParse("{\"kind\":\"DEPT\",\"value\":\"D 12\"}"))).field());
        assertEquals("value", assertThrows(ApiException.class, () -> TenantHandler.member(Json.tryParse("{\"kind\":\"PERSON\",\"value\":\"svc_etl\"}"))).field(),
                "a service account's tenant is chosen when it is registered");
    }

    @Test
    void tenantIdsAreSafeForRedisKeys()
    {
        for (String ok : List.of("bi", "ads_2", "a1")) {
            assertEquals(true, Tenants.ID.matcher(ok).matches(), ok);
        }
        for (String bad : List.of("b", "1bi", "Bi", "bi-x", "bi{x}", "a".repeat(33), "")) {
            assertEquals(false, Tenants.ID.matcher(bad).matches(), bad);
        }
    }

    @Test
    void vipTierAndSixDimensionIsolationMergeAndValidate()
    {
        TenantHandler.Input created = input("{\"name\":\"旗舰\",\"trinoQuota\":50,\"sparkQuota\":10,\"trinoGroups\":[\"adhoc\"],"
                + "\"vipTier\":\"p0\",\"isolation\":{\"trino\":\"DEDICATED\",\"spark\":\"VIP_ELASTIC\"}}", null);
        assertEquals("P0", created.vipTier());
        assertEquals("DEDICATED", created.isolation().get("trino"));
        assertEquals("VIP_ELASTIC", created.isolation().get("spark"));
        assertEquals("SHARED", created.isolation().get("dbAnalytic"));

        Tenant existing = new Tenant("flagship", "旗舰", 50, 10, List.of("adhoc"), List.of(), List.of(), "P0", created.isolation());
        TenantHandler.Input updated = input("{\"isolation\":{\"dbAnalytic\":\"DEDICATED\"}}", existing);
        assertEquals("P0", updated.vipTier());
        assertEquals("DEDICATED", updated.isolation().get("trino"));
        assertEquals("DEDICATED", updated.isolation().get("dbAnalytic"));
        assertEquals("VIP_ELASTIC", updated.isolation().get("spark"));

        assertEquals("vipTier", assertThrows(ApiException.class, () -> input("{\"vipTier\":\"P9\"}", existing)).field());
        assertEquals("isolation", assertThrows(ApiException.class, () -> input("{\"isolation\":{\"unknown\":\"DEDICATED\"}}", existing)).field());
        assertEquals("isolation", assertThrows(ApiException.class, () -> input("{\"isolation\":{\"trino\":\"INVALID\"}}", existing)).field());
    }
}
