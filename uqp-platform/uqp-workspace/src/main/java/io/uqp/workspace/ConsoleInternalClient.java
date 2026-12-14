package io.uqp.workspace;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Calls {@code uqp-console}'s read-only {@code /internal/v1/workspace/**} endpoints using the dedicated
 * {@code workspace} internal token. Never touches {@code uqp_datasource_secret} or master encryption keys.
 */
public final class ConsoleInternalClient
{
    private static final Logger log = LoggerFactory.getLogger(ConsoleInternalClient.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    public record IdentitySnapshot(
            String account,
            List<String> deptPath,
            String tenant,
            String tenantName,
            String vipTier,
            int trinoQuota,
            int sparkQuota,
            String defaultResourceGroup,
            boolean dedicatedGateway,
            String dedicatedEndpoint,
            boolean platformAdmin,
            List<String> adminTenants,
            List<Map<String, Object>> visibleTenants,
            Instant revokedBefore,
            int reloadSeconds,
            String dayOffset)
    {
        /** Administrative scope is evaluated against the resolved Workspace tenant. */
        public boolean canAdministerTenant()
        {
            return platformAdmin || (tenant != null && !tenant.isBlank() && adminTenants != null && adminTenants.contains(tenant));
        }

        public String role()
        {
            if (platformAdmin) {
                return "platform_admin";
            }
            if (canAdministerTenant()) {
                return "tenant_admin";
            }
            return "member";
        }
    }

    private final String consoleBaseUrl;
    private final Path tokenFile;
    private final HttpClient http;

    public ConsoleInternalClient(String consoleBaseUrl, Path tokenFile, HttpClient http)
    {
        this.consoleBaseUrl = consoleBaseUrl.replaceAll("/+$", "");
        this.tokenFile = tokenFile;
        this.http = http;
    }

    public IdentitySnapshot fetchIdentity(String account)
            throws IOException
    {
        String encoded = URLEncoder.encode(account, StandardCharsets.UTF_8).replace("+", "%20");
        HttpResponse<String> resp = get("/internal/v1/workspace/identity/" + encoded);
        if (resp.statusCode() != 200) {
            log.warn("Console workspace identity call returned HTTP {} for {}", resp.statusCode(), account);
            throw new IOException("控制台身份解析服务返回 HTTP " + resp.statusCode());
        }
        JsonNode root = WorkspaceJson.tryParse(resp.body());
        if (root == null || !account.equals(root.path("account").textValue())
                || !root.path("tenant").isTextual() || root.path("tenant").asText().isBlank()) {
            throw new IOException("控制台返回的账号不匹配或缺少租户");
        }
        if (root.has("platformAdmin") && !root.get("platformAdmin").isBoolean()) {
            throw new IOException("控制台返回的平台管理员标记无效");
        }
        List<String> deptPath = identityList(root, "deptPath");
        List<String> adminTenants = identityList(root, "adminTenants");
        List<Map<String, Object>> visibleTenants = new ArrayList<>();
        root.path("visibleTenants").forEach(n -> {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("id", n.path("id").asText(""));
            t.put("name", n.path("name").asText(""));
            visibleTenants.add(t);
        });
        Instant revokedBefore = null;
        if (root.hasNonNull("revokedBefore")) {
            try {
                revokedBefore = Instant.parse(root.get("revokedBefore").asText());
            }
            catch (DateTimeParseException e) {
                throw new IOException("控制台返回的会话吊销时间无效", e);
            }
        }
        return new IdentitySnapshot(
                account,
                deptPath,
                root.path("tenant").asText(),
                root.path("tenantName").asText("公共租户"),
                root.path("vipTier").asText("NONE"),
                root.path("trinoQuota").asInt(0),
                root.path("sparkQuota").asInt(0),
                root.hasNonNull("defaultResourceGroup") ? root.get("defaultResourceGroup").asText() : null,
                root.path("dedicatedGateway").asBoolean(false),
                root.hasNonNull("dedicatedEndpoint") ? root.get("dedicatedEndpoint").asText() : null,
                root.path("platformAdmin").asBoolean(false),
                adminTenants,
                List.copyOf(visibleTenants),
                revokedBefore,
                root.path("reloadSeconds").asInt(10),
                root.path("dayOffset").asText("+08:00"));
    }

    private static List<String> identityList(JsonNode root, String field)
            throws IOException
    {
        if (!root.has(field)) {
            return List.of();
        }
        if (!root.get(field).isArray()) {
            throw new IOException("控制台身份字段无效 " + field);
        }
        List<String> entries = new ArrayList<>();
        for (JsonNode value : root.get(field)) {
            if (!value.isTextual() || value.textValue().isBlank()) {
                throw new IOException("控制台身份字段无效 " + field);
            }
            entries.add(value.textValue());
        }
        return List.copyOf(entries);
    }

    public JsonNode fetchQuota(String tenant, String account)
            throws IOException
    {
        String qs = "?tenant=" + URLEncoder.encode(tenant, StandardCharsets.UTF_8).replace("+", "%20")
                + "&account=" + URLEncoder.encode(account == null ? "" : account, StandardCharsets.UTF_8).replace("+", "%20");
        HttpResponse<String> resp = get("/internal/v1/workspace/quota" + qs);
        if (resp.statusCode() != 200) {
            throw new IOException("控制台配额查询返回 HTTP " + resp.statusCode());
        }
        JsonNode root = WorkspaceJson.tryParse(resp.body());
        if (root == null) {
            throw new IOException("控制台配额响应解析失败");
        }
        return root;
    }

    public List<Map<String, Object>> fetchServiceAccounts(String tenant)
            throws IOException
    {
        String qs = "?tenant=" + URLEncoder.encode(tenant, StandardCharsets.UTF_8).replace("+", "%20");
        HttpResponse<String> resp = get("/internal/v1/workspace/service-accounts" + qs);
        if (resp.statusCode() != 200) {
            return List.of();
        }
        JsonNode root = WorkspaceJson.tryParse(resp.body());
        if (root == null || !root.path("serviceAccounts").isArray()) {
            return List.of();
        }
        List<Map<String, Object>> list = new ArrayList<>();
        for (JsonNode n : root.path("serviceAccounts")) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("account", n.path("account").asText(""));
            m.put("ownerId", n.path("ownerId").asText(""));
            m.put("workload", n.path("workload").asText("ETL"));
            m.put("status", n.path("status").asText("ACTIVE"));
            if (!String.valueOf(m.get("account")).isBlank()) {
                list.add(m);
            }
        }
        return list;
    }

    private HttpResponse<String> get(String pathAndQuery)
            throws IOException
    {
        String token = Files.readString(tokenFile, StandardCharsets.UTF_8).trim();
        HttpRequest req = HttpRequest.newBuilder(URI.create(consoleBaseUrl + pathAndQuery))
                .timeout(TIMEOUT)
                .header("Authorization", "Bearer " + token)
                .GET()
                .build();
        try {
            return http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted calling uqp-console", e);
        }
    }
}
