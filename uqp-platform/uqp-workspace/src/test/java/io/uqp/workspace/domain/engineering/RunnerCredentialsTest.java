package io.uqp.workspace.domain.engineering;

import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.governance.ApprovalStore;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RunnerCredentialsTest
{
    private final String token = UUID.randomUUID().toString();
    private final String authorization = "Bearer " + token;
    private final String body = """
            {"tenant":"ops","servicePrincipalClientId":"daily"}
            """;
    private final Map<String, String> service = Map.of("tenant", "ops", "servicePrincipalClientId", "daily",
            "tokenSha256", ApprovalStore.sha256Hex(token));

    @Test
    void refusesImplicitTrustAndAmbiguousBindings()
    {
        assertThrows(WorkspaceApiException.class, () -> new RunnerCredentials(null).verify(authorization, body));
        assertThrows(IllegalArgumentException.class, () -> new RunnerCredentials("[]"));
        assertThrows(IllegalArgumentException.class, () -> new RunnerCredentials(WorkspaceJson.write(List.of(service, service))));
        assertThrows(IllegalArgumentException.class, () -> new RunnerCredentials(WorkspaceJson.write(List.of(
                service, Map.of("tenant", "other", "servicePrincipalClientId", "daily", "tokenSha256", ApprovalStore.sha256Hex(token))))));
    }

    @Test
    void rejectsCredentialReuseAcrossTenantsAndPrincipalsAndAmbiguousBodies()
    {
        var credentials = new RunnerCredentials(WorkspaceJson.write(List.of(service)));
        assertEquals("ops", credentials.verify(authorization, body).get("tenant").asText());
        for (String invalid : List.of(authorization + "x", token, "Basic " + token)) {
            assertEquals(403, assertThrows(WorkspaceApiException.class, () -> credentials.verify(invalid, body)).status());
        }
        for (String other : List.of(body.replace("ops", "other"), body.replace("daily", "other"))) {
            assertEquals(403, assertThrows(WorkspaceApiException.class, () -> credentials.verify(authorization, other)).status());
        }
        for (String invalid : List.of(body + " {}", body.replace("{", "{\"tenant\":\"x\","), "x".repeat(8193))) {
            assertEquals(400, assertThrows(WorkspaceApiException.class, () -> credentials.verify(authorization, invalid)).status());
        }
    }
}
