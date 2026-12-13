package io.uqp.workspace.api;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import io.uqp.workspace.ConsoleInternalClient;
import io.uqp.workspace.ConsoleInternalClient.IdentitySnapshot;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import io.uqp.workspace.store.WorkspaceStore;
import io.uqp.workspace.store.WorkspaceStore.CliRequest;
import io.uqp.workspace.store.WorkspaceStore.QueryDraft;
import io.uqp.workspace.support.SqlSafetyGuard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static io.uqp.workspace.WorkspaceApiException.badRequest;

/** A bounded CLI surface. Browser routes continue to require the Workspace session cookie. */
public final class CliQueryRoutes
{
    private static final String ROOT = "/ws/api/v1/cli/queries";
    private static final Set<String> FIELDS = Set.of("name", "description", "sql", "cid", "catalog", "schema", "tags");
    // Mask quoted text/comments only for the save-time precheck. Execution is enforced by the gateway.
    private static final Pattern QUOTED_OR_COMMENT = Pattern.compile(
            "'(?:''|[^'])*+'|\"(?:\"\"|[^\"])*+\"|--[^\\r\\n]*|(?s:/\\*.*?\\*/)");
    private final WorkspaceStore store;
    private final TrinoStatementBridge bridge;
    private final ConsoleInternalClient console;

    public CliQueryRoutes(WorkspaceStore store, TrinoStatementBridge bridge, ConsoleInternalClient console)
    {
        this.store = store;
        this.bridge = bridge;
        this.console = console;
    }

    public void register(JavalinDefaultRoutingApi app)
    {
        app.post(ROOT, this::create);
        app.get(ROOT, ctx -> {
            IdentitySnapshot user = authenticate(ctx);
            ctx.json(Map.of("queries", store.listQuerySummaries(user.tenant(), user.account(), admin(user))));
        });
        app.get(ROOT + "/{id}", ctx -> {
            IdentitySnapshot user = authenticate(ctx);
            ctx.json(store.getQuery(user.tenant(), user.account(), admin(user), ctx.pathParam("id")));
        });
    }

    private static boolean admin(IdentitySnapshot user)
    {
        return user.platformAdmin() || user.adminTenants().contains(user.tenant());
    }

    private static String bearer(Context ctx)
    {
        String header = ctx.header("Authorization");
        if (ctx.cookie(WorkspaceAuth.COOKIE_NAME) != null || header == null
                || !header.regionMatches(true, 0, "Bearer ", 0, 7)
                || !header.substring(7).matches("[!-~]+")) {
            throw WorkspaceApiException.unauthorized("PERSONAL_TOKEN_REQUIRED", "请仅使用个人 Bearer 凭证访问工作台查询");
        }
        return header.substring(7);
    }

    private IdentitySnapshot authenticate(Context ctx)
    {
        String account = bridge.verifyPersonalToken(bearer(ctx), ctx.ip());
        try {
            return console.fetchIdentity(account);
        }
        catch (IOException e) {
            throw new WorkspaceApiException(502, "IDENTITY_UNAVAILABLE", "暂时无法确认工作台账号和租户");
        }
    }

    private void create(Context ctx)
    {
        IdentitySnapshot user = authenticate(ctx);
        JsonNode body = WorkspaceJson.tryParse(ctx.body());
        if (body == null || !body.isObject()) {
            throw badRequest("INVALID_BODY", "请提供 JSON 查询定义");
        }
        body.fieldNames().forEachRemaining(field -> {
            if (!FIELDS.contains(field)) {
                throw badRequest("INVALID_FIELD", "仅支持查询定义字段，账号和租户由工作台确定");
            }
        });
        String name = text(body, "name", 200);
        String sql = text(body, "sql", 65536);
        String cid = text(body, "cid", 64);
        String catalog = text(body, "catalog", 128);
        String schema = text(body, "schema", 128);
        String description = text(body, "description", 4096);
        List<String> tags = tags(body);
        if (name.isBlank() || (cid.isBlank() && catalog.isBlank())) {
            throw badRequest("MISSING_QUERY_TARGET", "请提供查询名称及 --cid 或 --catalog");
        }
        String check = QUOTED_OR_COMMENT.matcher(sql).replaceAll(" ");
        if (check.contains("'") || check.contains("\"") || !SqlSafetyGuard.isReadOnlySql(check)) {
            throw badRequest("READ_ONLY_QUERY_REQUIRED", "请保存一条只读分析 SQL");
        }
        String key = ctx.header("Idempotency-Key");
        if (key != null && !key.matches("[a-zA-Z0-9._:-]{1,128}")) {
            throw badRequest("INVALID_REQUEST_ID", "请求编号应为 1 至 128 位英文字母、数字、点、冒号、下划线或短横线");
        }
        var target = SavedQueryTarget.resolve(cid, catalog,
                bridge.listCatalogs(user.tenant(), user.account(), bearer(ctx), ctx.ip(), user.dedicatedEndpoint()));
        QueryDraft draft = new QueryDraft(name, description, sql, target.cid(), target.catalog(), schema, "TRINO", tags);
        String hash = fingerprint(draft);
        CliRequest request = new CliRequest(key == null ? "auto:" + hash : key, hash, ctx.ip());
        var result = store.createQuery(user.tenant(), user.account(), null, draft, request);
        ctx.status(result.created() ? 201 : 200).json(result.query());
    }

    private static String text(JsonNode root, String field, int maxLength)
    {
        JsonNode value = root.get(field);
        if (value == null || value.isNull()) {
            return "";
        }
        if (!value.isTextual() || value.asText().length() > maxLength || value.asText().indexOf(0) >= 0) {
            throw badRequest("INVALID_FIELD", field + " 必须是长度不超过 " + maxLength + " 的文本");
        }
        return value.asText().strip();
    }

    private static List<String> tags(JsonNode root)
    {
        if (!root.hasNonNull("tags")) {
            return List.of();
        }
        JsonNode array = root.get("tags");
        if (!array.isArray() || array.size() > 32) {
            throw badRequest("INVALID_TAGS", "最多支持 32 个标签");
        }
        List<String> result = new ArrayList<>();
        for (JsonNode tag : array) {
            if (!tag.isTextual() || tag.asText().isBlank() || tag.asText().length() > 64 || tag.asText().indexOf(0) >= 0) {
                throw badRequest("INVALID_TAGS", "标签须为 1 至 64 字符的文本");
            }
            result.add(tag.asText().strip());
        }
        return List.copyOf(result);
    }

    private static String fingerprint(QueryDraft draft)
    {
        try {
            byte[] json = WorkspaceJson.write(draft).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json));
        }
        catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
