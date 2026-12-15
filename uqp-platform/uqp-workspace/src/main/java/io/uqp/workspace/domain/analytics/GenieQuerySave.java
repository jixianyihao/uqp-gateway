package io.uqp.workspace.domain.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.store.WorkspaceStore.CliRequest;
import io.uqp.workspace.store.WorkspaceStore.QueryCreation;
import io.uqp.workspace.store.WorkspaceStore.QueryDraft;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static io.uqp.workspace.support.StoreSupport.nonBlank;
import static io.uqp.workspace.support.StoreSupport.str;

/** A private saved query can only be built from the current space's deterministic aggregate plan. */
record GenieQuerySave(String name, String question, JsonNode context, String queryFingerprint, String requestKey)
{
    private static final Pattern UUID_V4 = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");

    record Resolved(GenieQueryPlanner.Plan query, QueryDraft draft) {}

    static GenieQuerySave parse(JsonNode body, String question)
    {
        String rawName = body.get("name").textValue();
        String name = rawName.strip();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 100 || rawName.codePoints().anyMatch(Character::isISOControl)) {
            throw WorkspaceApiException.badRequest("INVALID_GENIE_QUERY", "查询名称须为 1 到 100 个字符，且不能包含控制字符");
        }
        String key = body.get("requestKey").textValue();
        String fingerprint = body.get("queryFingerprint").textValue();
        if (!UUID_V4.matcher(key).matches() || !fingerprint.matches("[0-9a-f]{64}")) {
            throw WorkspaceApiException.badRequest("INVALID_GENIE_QUERY", "请使用本次问数的查询指纹和有效的请求编号");
        }
        return new GenieQuerySave(name, question, body.get("context"), fingerprint, key);
    }

    Resolved resolve(AuthenticatedUser user, String spaceId, Map<String, Object> space)
    {
        String cid = str(space.get("cid")).strip();
        String engine = nonBlank(str(space.get("engine")), "TRINO");
        var query = new GenieQueryPlanner(space).plan(question, context, false);
        if (cid.isEmpty() || !"TRINO".equals(engine) || !query.controlledAggregate()) throw changed();
        var source = query.source();
        String sql = query.sql();
        if (!queryFingerprint.equals(fingerprint(user, spaceId, cid, engine, source, sql))) throw changed();
        return new Resolved(query, new QueryDraft(name, "", sql, cid, source.catalog(), source.schema(), engine, List.of()));
    }

    // Detect a changed target, date window, or SQL. This is not an authorization token.
    static String fingerprint(AuthenticatedUser user, String spaceId, String cid, String engine,
            GenieQueryPlanner.Source source, String sql)
    {
        return digest(List.of(user.tenant(), user.account(), spaceId, cid, engine, source.name(), sql));
    }

    CliRequest request(String clientIp)
    {
        // Validated context contains only scalar fields and the ordered groupBy array.
        var sorted = new TreeMap<String, JsonNode>();
        if (context != null) context.properties().forEach(entry -> sorted.put(entry.getKey(), entry.getValue()));
        return CliRequest.genie(requestKey, digest(List.of(name, question, sorted, queryFingerprint)), clientIp);
    }

    Map<String, Object> receipt(AuthenticatedUser user, QueryDraft draft, QueryCreation result)
    {
        // The owner can edit a query between a committed save and an idempotent retry.
        var saved = result.query();
        if (!user.tenant().equals(saved.get("tenantId")) || !user.account().equals(saved.get("owner"))
                || !draft.name().equals(saved.get("name")) || !draft.sql().equals(saved.get("sql"))
                || !draft.cid().equals(saved.get("cid")) || !draft.catalog().equals(saved.get("catalog"))
                || !draft.schema().equals(saved.get("schema")) || !draft.engine().equals(saved.get("engine"))) {
            throw changed();
        }
        return Map.of("id", saved.get("id"), "name", name, "owner", user.account(), "created", result.created());
    }

    static WorkspaceApiException changed()
    {
        return new WorkspaceApiException(409, "GENIE_QUERY_CHANGED", "问题、数据来源或已保存查询发生变化，请重新问数并核对后保存");
    }

    private static String digest(List<?> fields)
    {
        try {
            byte[] canonical = WorkspaceJson.write(fields).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(canonical));
        }
        catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
