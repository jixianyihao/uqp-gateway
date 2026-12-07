package io.uqp.console.api;

import io.uqp.console.api.InternalHandler.PoolInfo;
import io.uqp.console.api.InternalHandler.PoolLookup;
import io.uqp.console.http.ApiException;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Connection endpoint ETag behavior and P0-7 fail-closed, scope-aware pool credential isolation.
 */
class InternalHandlerTest
{
    private static final byte[] CT = "ciphertext-1".getBytes(StandardCharsets.UTF_8);

    private static PoolLookup lookup(
            Map<String, String> configuredByUsage,
            Map<String, PoolInfo> pools,
            Set<String> grantedTenants)
    {
        return new PoolLookup()
        {
            @Override
            public String configuredPool(String cid, String usage)
            {
                return configuredByUsage.get(usage);
            }

            @Override
            public PoolInfo pool(String poolName)
            {
                return pools.getOrDefault(poolName, new PoolInfo(false, null));
            }

            @Override
            public boolean tenantGrantAllowed(String cid, String ownerTenant)
            {
                return grantedTenants.isEmpty() || grantedTenants.contains(ownerTenant);
            }
        };
    }

    @Test
    void connectionEtagFollowsEveryChangeOfTheStoredCredential()
    {
        String etag = InternalHandler.connectionEtag("MYSQL", 1, 3, CT);
        assertTrue(etag.matches("\"[0-9a-f]{24}\""), etag);
        assertEquals(etag, InternalHandler.connectionEtag("MYSQL", 1, 3, CT.clone()), "stable for the same row");
        assertNotEquals(etag, InternalHandler.connectionEtag("MYSQL", 1, 4, CT), "new secret version");
        assertNotEquals(etag, InternalHandler.connectionEtag("MYSQL", 2, 3, CT), "re-encrypted under another master key");
        assertNotEquals(etag, InternalHandler.connectionEtag("MYSQL", 1, 3, "ciphertext-2".getBytes(StandardCharsets.UTF_8)), "new ciphertext");
        assertNotEquals(etag, InternalHandler.connectionEtag("DORIS", 1, 3, CT), "another engine");
    }

    @Test
    void ifNoneMatchAcceptsListsWeakTagsAndStar()
    {
        String etag = "\"abc\"";
        assertTrue(InternalHandler.notModified("\"abc\"", etag));
        assertTrue(InternalHandler.notModified("W/\"abc\"", etag));
        assertTrue(InternalHandler.notModified("\"x\", \"abc\"", etag));
        assertTrue(InternalHandler.notModified("*", etag));
        assertFalse(InternalHandler.notModified("\"abd\"", etag));
        assertFalse(InternalHandler.notModified("abc", etag), "an unquoted value is not the same tag");
        assertFalse(InternalHandler.notModified("", etag));
        assertFalse(InternalHandler.notModified(null, etag));
    }

    @Test
    void poolBoundTokenRequiresRegisteredMatchingPoolUsageAndTenantGrant()
    {
        Map<String, PoolInfo> pools = Map.of(
                "db-bi-1", new PoolInfo(true, "bi"),
                "db-ads-1", new PoolInfo(true, "ads"),
                "db-serving-g1", new PoolInfo(true, null));
        Map<String, String> configured = Map.of(
                "analytic", "db-bi-1",
                "serving", "db-serving-g1");

        // Missing/unregistered pool in uqp_adapter_group -> 403 POOL_DATASOURCE_DENIED.
        ApiException unknownPool = assertThrows(ApiException.class,
                () -> InternalHandler.enforcePoolAccess("48", "analytic", "db-ghost", null, lookup(configured, pools, Set.of())));
        assertEquals(403, unknownPool.status());
        assertEquals("POOL_DATASOURCE_DENIED", unknownPool.code());

        // Wrong pool (db-ads-1 trying to read db-bi-1's datasource) -> 403 POOL_DATASOURCE_DENIED.
        ApiException wrongPool = assertThrows(ApiException.class,
                () -> InternalHandler.enforcePoolAccess("48", "analytic", "db-ads-1", null, lookup(configured, pools, Set.of("ads", "bi"))));
        assertEquals(403, wrongPool.status());
        assertEquals("POOL_DATASOURCE_DENIED", wrongPool.code());

        // Wrong usage (db-bi-1 is bound to analytic, trying to read serving) -> 403 POOL_DATASOURCE_DENIED.
        ApiException wrongUsage = assertThrows(ApiException.class,
                () -> InternalHandler.enforcePoolAccess("48", "serving", "db-bi-1", null, lookup(configured, pools, Set.of("bi"))));
        assertEquals(403, wrongUsage.status());
        assertEquals("POOL_DATASOURCE_DENIED", wrongUsage.code());

        // Inactive or unconfigured datasource (configuredPool == null) -> fail-closed 403 POOL_DATASOURCE_DENIED.
        ApiException inactive = assertThrows(ApiException.class,
                () -> InternalHandler.enforcePoolAccess("48", "analytic", "db-bi-1", null, lookup(Map.of(), pools, Set.of("bi"))));
        assertEquals(403, inactive.status());
        assertEquals("POOL_DATASOURCE_DENIED", inactive.code());

        // Dedicated pool whose owner_tenant is not in non-empty tenant grants -> 403 POOL_DATASOURCE_DENIED.
        ApiException ungranted = assertThrows(ApiException.class,
                () -> InternalHandler.enforcePoolAccess("48", "analytic", "db-bi-1", null, lookup(configured, pools, Set.of("public"))));
        assertEquals(403, ungranted.status());
        assertEquals("POOL_DATASOURCE_DENIED", ungranted.code());

        // Matching pool + usage + tenant grant -> allowed (even if untrusted headerPool differs, header is ignored).
        InternalHandler.enforcePoolAccess("48", "analytic", "db-bi-1", "db-ads-1", lookup(configured, pools, Set.of("bi")));
        // Matching pool + usage + empty grant list (shared across tenants) -> allowed.
        InternalHandler.enforcePoolAccess("48", "analytic", "db-bi-1", null, lookup(configured, pools, Set.of()));
    }

    @Test
    void sharedAdapterTokenCannotReadDedicatedPoolEvenWithSpoofedHeader()
    {
        Map<String, PoolInfo> pools = Map.of(
                "db-bi-1", new PoolInfo(true, "bi"),
                "db-analytic-g1", new PoolInfo(true, null),
                "db-serving-g1", new PoolInfo(true, null));
        Map<String, String> configured = Map.of(
                "analytic", "db-bi-1",
                "serving", "db-serving-g1");

        // Shared token reading analytic (dedicated db-bi-1) with no header -> 403 POOL_TOKEN_REQUIRED.
        ApiException noHeader = assertThrows(ApiException.class,
                () -> InternalHandler.enforcePoolAccess("48", "analytic", null, null, lookup(configured, pools, Set.of())));
        assertEquals(403, noHeader.status());
        assertEquals("POOL_TOKEN_REQUIRED", noHeader.code());

        // Shared token spoofing X-Uqp-Adapter-Pool with a shared pool name MUST STILL be rejected with 403 POOL_TOKEN_REQUIRED!
        ApiException spoofedSharedHeader = assertThrows(ApiException.class,
                () -> InternalHandler.enforcePoolAccess("48", "analytic", null, "db-analytic-g1", lookup(configured, pools, Set.of())));
        assertEquals(403, spoofedSharedHeader.status());
        assertEquals("POOL_TOKEN_REQUIRED", spoofedSharedHeader.code());

        // Shared token supplying a dedicated pool in X-Uqp-Adapter-Pool -> 403 POOL_TOKEN_REQUIRED.
        ApiException dedicatedHeader = assertThrows(ApiException.class,
                () -> InternalHandler.enforcePoolAccess("48", "serving", null, "db-bi-1", lookup(configured, pools, Set.of())));
        assertEquals(403, dedicatedHeader.status());
        assertEquals("POOL_TOKEN_REQUIRED", dedicatedHeader.code());

        // Shared token supplying a different shared pool in X-Uqp-Adapter-Pool -> 403 POOL_DATASOURCE_DENIED.
        ApiException crossSharedPool = assertThrows(ApiException.class,
                () -> InternalHandler.enforcePoolAccess("48", "serving", null, "db-analytic-g1", lookup(configured, pools, Set.of())));
        assertEquals(403, crossSharedPool.status());
        assertEquals("POOL_DATASOURCE_DENIED", crossSharedPool.code());

        // Shared token reading serving (bound to shared db-serving-g1) with matching or absent header -> allowed.
        InternalHandler.enforcePoolAccess("48", "serving", null, null, lookup(configured, pools, Set.of()));
        InternalHandler.enforcePoolAccess("48", "serving", null, "db-serving-g1", lookup(configured, pools, Set.of()));
    }
}
