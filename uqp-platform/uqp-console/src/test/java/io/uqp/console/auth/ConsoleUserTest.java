package io.uqp.console.auth;

import io.uqp.console.http.ApiException;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** LLD 11.3: who may see and change which tenant's rows; the tenant comes from the request or the stored row. */
class ConsoleUserTest
{
    private static final ConsoleUser ROOT = new ConsoleUser("root_admin", true, Set.of());
    private static final ConsoleUser LI = new ConsoleUser("li", false, Set.of("bi", "ads"));
    private static final ConsoleUser NOBODY = new ConsoleUser("bob", false, Set.of());

    @Test
    void platformAdminsAndTenantAdminsMayUseTheConsoleOthersMayNot()
    {
        assertTrue(ROOT.hasRole());
        assertTrue(LI.hasRole());
        assertFalse(NOBODY.hasRole(), "a removed tenant admin has no role left");
    }

    @Test
    void platformAdminsSeeEveryTenantATenantAdminOnlyHisOwn()
    {
        assertTrue(ROOT.canSee("games"));
        assertTrue(ROOT.canSee(null), "rows of no tenant are the platform's");
        assertTrue(LI.canSee("bi"));
        assertFalse(LI.canSee("games"));
        assertFalse(LI.canSee("public"));
        assertFalse(LI.canSee(null));
        ConsoleUser withPublic = new ConsoleUser("li", false, Set.of("public", "bi"));
        assertFalse(withPublic.canSee("public"), "public tenant is always hidden from tenant admins");
        assertTrue(withPublic.canSee("bi"));
        assertFalse(new ConsoleUser("only_pub", false, Set.of("public")).hasRole());
        ApiException e = assertThrows(ApiException.class, () -> LI.requireTenant("games"));
        assertEquals(403, e.status());
        assertEquals("NOT_YOUR_TENANT", e.code());
    }

    @Test
    void createsNameTheTenantInTheRequest()
    {
        assertEquals("bi", LI.tenantForCreate("bi"));
        assertEquals("bi", LI.tenantForCreate(" bi "));
        assertEquals("tenant", assertThrows(ApiException.class, () -> LI.tenantForCreate(null)).field(), "no current tenant in the session");
        assertEquals("tenant", assertThrows(ApiException.class, () -> ROOT.tenantForCreate("  ")).field());
        assertEquals(403, assertThrows(ApiException.class, () -> LI.tenantForCreate("games")).status());
        assertEquals("games", ROOT.tenantForCreate("games"));
    }

    @Test
    void updatesAndDeletesUseTheStoredRowsTenant()
    {
        assertDoesNotThrow(() -> LI.requireStored("bi", null));
        assertDoesNotThrow(() -> LI.requireStored("bi", "bi"));
        assertEquals(403, assertThrows(ApiException.class, () -> LI.requireStored("games", null)).status(),
                "the row's tenant decides, whatever the request says");
        assertEquals(403, assertThrows(ApiException.class, () -> LI.requireStored("games", "bi")).status());
        ApiException move = assertThrows(ApiException.class, () -> LI.requireStored("bi", "ads"));
        assertEquals("tenant", move.field(), "an update never moves a row: moving is its own operation");
        assertEquals("tenant", assertThrows(ApiException.class, () -> ROOT.requireStored("bi", "ads")).field());
    }

    @Test
    void listsShowTheNamedTenantOrEverythingTheCallerMaySee()
    {
        assertNull(ROOT.listFilter(null));
        assertNull(LI.listFilter(" "), "no filter: the handler keeps the tenants he may see");
        assertEquals("bi", LI.listFilter("bi"));
        assertEquals(403, assertThrows(ApiException.class, () -> LI.listFilter("games")).status());
    }

    @Test
    void tenantAdminsIssueOnlyStandardTokens()
    {
        assertDoesNotThrow(() -> LI.requireTokenLevel("standard"));
        ApiException e = assertThrows(ApiException.class, () -> LI.requireTokenLevel("trusted"));
        assertEquals("STANDARD_ONLY", e.code());
        assertDoesNotThrow(() -> ROOT.requireTokenLevel("trusted"));
    }

    @Test
    void platformOnlyWorkIsRefusedToTenantAdmins()
    {
        ApiException e = assertThrows(ApiException.class, () -> LI.requirePlatformAdmin("迁移资源组"));
        assertEquals(403, e.status());
        assertEquals("PLATFORM_ADMIN_ONLY", e.code());
        assertTrue(e.getMessage().startsWith("迁移资源组"));
        assertDoesNotThrow(() -> ROOT.requirePlatformAdmin("迁移资源组"));
    }
}
