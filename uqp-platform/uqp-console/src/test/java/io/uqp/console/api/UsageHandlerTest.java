package io.uqp.console.api;

import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The checks in front of the gateway's reset and release (UqpPlatformResource#resetUsage / #releaseSlot), which accept
 * any meter name or window and then silently clear nothing.
 */
class UsageHandlerTest
{
    private static ApiException rejectedReset(String json)
    {
        return assertThrows(ApiException.class, () -> UsageHandler.checkReset(Json.tryParse(json)), json);
    }

    @Test
    void resetAcceptsEveryFormTheGatewayReads()
    {
        // The body verify-all-e2e.py sends.
        assertEquals("rg_default", UsageHandler.checkReset(Json.tryParse(
                "{\"rg\":\"rg_default\",\"account\":\"alice\",\"meter\":\"cpu\",\"scope\":\"1d\",\"reason\":\"e2e-reset\"}")));
        // The body the console UI sends.
        assertEquals("rg_vip", UsageHandler.checkReset(Json.tryParse(
                "{\"resourceGroup\":\"rg_vip\",\"meter\":\"spark\",\"scope\":\"7d\",\"reason\":\"x\"}")));
        assertEquals("rg_vip", UsageHandler.checkReset(Json.tryParse("{\"resourceGroup\":\"rg_vip\",\"rg\":\"other\"}")), "resourceGroup wins");
        assertEquals("rg_vip", UsageHandler.checkReset(Json.tryParse("{\"resourceGroup\":null,\"rg\":\"rg_vip\",\"days\":7}")));
        assertEquals("rg_vip", UsageHandler.checkReset(Json.tryParse("{\"rg\":\"rg_vip\",\"scope\":\"7D\",\"meter\":null}")));
    }

    @Test
    void resetRejectsWhatWouldClearNothing()
    {
        assertEquals("resourceGroup", rejectedReset("{\"meter\":\"cpu\"}").field());
        assertEquals("resourceGroup", rejectedReset("{\"rg\":\"  \"}").field());
        assertEquals("resourceGroup", rejectedReset("{\"rg\":null}").field());
        assertEquals("resourceGroup", rejectedReset("{\"resourceGroup\":[\"rg_default\"]}").field());
        assertEquals("meter", rejectedReset("{\"rg\":\"rg_default\",\"meter\":\"CPU\"}").field(), "the meter is part of the Redis key");
        assertEquals("meter", rejectedReset("{\"rg\":\"rg_default\",\"meter\":\"memory\"}").field());
        assertEquals("scope", rejectedReset("{\"rg\":\"rg_default\",\"scope\":\"30d\"}").field());
        assertEquals("days", rejectedReset("{\"rg\":\"rg_default\",\"days\":3}").field());
        assertEquals("days", rejectedReset("{\"rg\":\"rg_default\",\"days\":\"7\"}").field());
        assertEquals("VALIDATION_FAILED", rejectedReset("{}").code());
    }

    @Test
    void releaseNeedsTheIdOfARunningQuery()
    {
        UsageHandler.checkRelease(Json.tryParse("{\"queryId\":\"20261201_000001_00001_abcde\"}"));
        for (String bad : List.of("{}", "{\"queryId\":\"\"}", "{\"queryId\":null}", "{\"queryId\":{}}", "{\"queryId\":\"p_0c1d\"}")) {
            ApiException e = assertThrows(ApiException.class, () -> UsageHandler.checkRelease(Json.tryParse(bad)), bad);
            assertEquals("queryId", e.field(), bad);
        }
    }

    @Test
    void queryCancelAlsoValidatesRunningQueryId()
    {
        UsageHandler.checkRelease(Json.tryParse("{\"queryId\":\"20261205_000001_00001_uqpa1234\"}"));
        ApiException pending = assertThrows(ApiException.class, () -> UsageHandler.checkRelease(Json.tryParse("{\"queryId\":\"p_wait\"}")));
        assertEquals("queryId", pending.field());
    }
}
