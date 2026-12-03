package io.uqp.console.clients;

import io.uqp.console.http.Json;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** gw-auth-serving F11 on the console's login: a token issued to another application does not sign anyone in. */
class SsoClientTest
{
    private static SsoClient.Introspection read(String json)
    {
        return SsoClient.read(Json.tryParse(json), "uqp-gateway");
    }

    @Test
    void anActiveTokenForThePlatformSignsIn()
    {
        SsoClient.Introspection ok = read("{\"active\":true,\"sub\":\"vip_admin\",\"aud\":\"uqp-gateway\",\"exp\":1}");
        assertTrue(ok.active());
        assertEquals("vip_admin", ok.account());
        assertTrue(read("{\"active\":true,\"sub\":\"vip_admin\",\"aud\":[\"other\",\"uqp-gateway\"]}").active(), "aud may be a list");
    }

    @Test
    void otherAudiencesInactiveTokensAndMissingSubjectsDoNot()
    {
        for (String json : new String[] {
                "{\"active\":true,\"sub\":\"vip_admin\",\"aud\":\"crm-app\"}",
                "{\"active\":true,\"sub\":\"vip_admin\",\"aud\":[\"crm-app\"]}",
                "{\"active\":true,\"sub\":\"vip_admin\"}",
                "{\"active\":false,\"sub\":\"vip_admin\",\"aud\":\"uqp-gateway\"}",
                "{\"active\":true,\"sub\":\" \",\"aud\":\"uqp-gateway\"}",
                "{\"active\":true,\"sub\":\"vip_admin\",\"aud\":[1,{\"x\":\"uqp-gateway\"}]}"}) {
            SsoClient.Introspection no = read(json);
            assertFalse(no.active(), json);
            assertNull(no.account(), json);
        }
    }
}
