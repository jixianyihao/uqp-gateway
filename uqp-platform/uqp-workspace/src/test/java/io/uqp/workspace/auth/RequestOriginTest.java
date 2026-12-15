package io.uqp.workspace.auth;

import io.uqp.workspace.WorkspaceApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RequestOriginTest
{
    @Test
    void servletAuthorityDoesNotRequireHttp11HostHeader()
    {
        assertEquals("https://127.0.0.1:28483", SecurityGuards.requestOrigin(request("127.0.0.1", 28483, Map.of()), false));
        assertEquals("https://[::1]", SecurityGuards.requestOrigin(request("::1", 443, Map.of()), false));
        assertEquals("https://[::1]:8443", SecurityGuards.requestOrigin(request("[::1]", 8443, Map.of()), true));
        assertThrows(WorkspaceApiException.class, () -> SecurityGuards.requestOrigin(request(null, 443, Map.of()), false));
    }

    @Test
    void onlyTrustedProxyMaySupplyPublicOrigin()
    {
        var request = request("workspace.local", 8443, Map.of(
                "X-Forwarded-Host", "public.local:8080, internal.local",
                "X-Forwarded-Proto", "http, https"));
        assertEquals("https://workspace.local:8443", SecurityGuards.requestOrigin(request, false));
        assertEquals("http://public.local:8080", SecurityGuards.requestOrigin(request, true));
        for (String host : new String[] {"user@host", "bad/path", "bad?query", "bad:70000", "bad#"}) {
            assertThrows(WorkspaceApiException.class, () -> SecurityGuards.requestOrigin(
                    request("workspace.local", 443, Map.of("X-Forwarded-Host", host)), true));
        }
    }

    private static HttpServletRequest request(String name, int port, Map<String, String> headers)
    {
        return (HttpServletRequest) Proxy.newProxyInstance(RequestOriginTest.class.getClassLoader(),
                new Class<?>[] {HttpServletRequest.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getScheme" -> "https";
                    case "getServerName" -> name;
                    case "getServerPort" -> port;
                    case "getHeader" -> headers.get(args[0]);
                    default -> throw new AssertionError(method);
                });
    }
}
