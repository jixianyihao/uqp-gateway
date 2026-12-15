package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.Context;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.governance.ApprovalStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;

/** Service-to-service only. The request can narrow a credential to its own scope, never choose another. */
public final class RunnerCredentials
{
    private static final int BODY_LIMIT = 8192;
    record Principal(String tenant, String client) {}
    private final Map<Principal, String> digests = new LinkedHashMap<>();

    public RunnerCredentials(String config)
    {
        if (config == null || config.isBlank()) return;
        var rows = decode(config);
        if (rows == null || !rows.isArray() || rows.isEmpty()) throw invalidConfig();
        var seen = new HashSet<String>();
        for (var row : rows) {
            String tenant = row.path("tenant").textValue();
            String client = row.path("servicePrincipalClientId").textValue();
            String sha = row.path("tokenSha256").textValue();
            if (!row.isObject() || row.size() != 3 || tenant == null || tenant.isBlank() || client == null || client.isBlank()
                    || sha == null || !sha.matches("[a-f0-9]{64}") || !seen.add(sha)
                    || digests.putIfAbsent(new Principal(tenant, client), sha) != null) throw invalidConfig();
        }
    }

    boolean configured(String tenant, String client)
    {
        return digests.containsKey(new Principal(tenant, client));
    }

    java.util.Set<Principal> principals()
    {
        return java.util.Set.copyOf(digests.keySet());
    }

    private static IllegalArgumentException invalidConfig()
    {
        return new IllegalArgumentException("Invalid UQP_ETL_RUNNER_CREDENTIALS; expected unique tenant/client pairs and token digests");
    }

    private static JsonNode decode(String text)
    {
        try {
            return WorkspaceJson.MAPPER.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(text);
        }
        catch (IOException malformed) {
            return null;
        }
    }

    JsonNode authenticate(Context ctx)
    {
        if (ctx.header("Cookie") != null || ctx.header("Origin") != null || ctx.header("Sec-Fetch-Site") != null
                || ctx.req().getHeaders("Authorization") == null
                || java.util.Collections.list(ctx.req().getHeaders("Authorization")).size() != 1) throw denied();
        return verify(ctx.header("Authorization"), ctx.body());
    }

    JsonNode verify(String authorization, String raw)
    {
        if (authorization == null || !authorization.matches("Bearer [a-zA-Z0-9_-]{32,256}") || digests.isEmpty()) throw denied();
        if (raw == null || raw.length() > BODY_LIMIT || raw.getBytes(StandardCharsets.UTF_8).length > BODY_LIMIT) {
            throw WorkspaceApiException.badRequest("INVALID_RUNNER_REQUEST", "执行回执过长");
        }
        JsonNode body = decode(raw);
        if (body == null || !body.isObject()) throw WorkspaceApiException.badRequest("INVALID_RUNNER_REQUEST", "执行回执格式无效");
        String sha = digests.get(new Principal(body.path("tenant").textValue(), body.path("servicePrincipalClientId").textValue()));
        if (sha == null || !MessageDigest.isEqual(sha.getBytes(StandardCharsets.US_ASCII),
                ApprovalStore.sha256Hex(authorization.substring(7)).getBytes(StandardCharsets.US_ASCII))) throw denied();
        return body;
    }

    private static WorkspaceApiException denied()
    {
        return WorkspaceApiException.forbidden("RUNNER_FORBIDDEN", "未授权的租户执行器");
    }
}
