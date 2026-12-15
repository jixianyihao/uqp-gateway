package io.uqp.workspace.domain.hub;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.workspace.WorkspaceApiException;

import java.util.List;
import java.util.Map;

import static io.uqp.workspace.gateway.TrinoStatementBridge.requireTrinoEngine;
import static io.uqp.workspace.support.StoreSupport.str;

/** Marketplace assets run through the SQL bridge. Spark submission is separate. */
record MarketplaceTarget(String cid, String catalog)
{
    static String validate(String engine, JsonNode payload)
    {
        String canonical = requireTrinoEngine(engine);
        requireTrinoEngine(field(payload, "engine"));
        requireTrinoEngine(field(payload, "defaultEngine"));
        for (String key : List.of("widgets", "cells")) {
            if (payload.hasNonNull(key) && !payload.get(key).isArray()) {
                throw WorkspaceApiException.badRequest("INVALID_FIELD", key + " 必须是数组");
            }
            for (JsonNode part : payload.path(key)) {
                if (!part.isObject()) {
                    throw WorkspaceApiException.badRequest("INVALID_FIELD", key + " 中的元素必须是对象");
                }
                requireTrinoEngine(field(part, "engine"));
            }
        }
        return canonical;
    }

    static String field(JsonNode node, String key)
    {
        JsonNode value = node.path(key);
        if (value.isMissingNode() || value.isNull()) return "";
        if (!value.isTextual() && !(value.isIntegralNumber() && (key.equals("cid") || key.equals("defaultCid")))) {
            throw WorkspaceApiException.badRequest("INVALID_FIELD", key + " 必须是字符串");
        }
        return value.asText().strip();
    }

    static List<MarketplaceTarget> directory(List<Map<String, Object>> catalogs)
    {
        return catalogs.stream()
                .filter(row -> "TRINO".equals(row.get("engine")))
                .map(row -> new MarketplaceTarget(str(row.get("cid")), str(row.get("catalog"))))
                .filter(target -> !target.cid.isBlank() && !target.catalog.isBlank())
                .toList();
    }

    private static String targetField(JsonNode source, String key, String defaultKey)
    {
        String value = field(source, key);
        String defaultValue = field(source, defaultKey);
        if (!value.isEmpty() && !defaultValue.isEmpty() && !value.equals(defaultValue)) {
            throw WorkspaceApiException.badRequest("INVALID_QUERY_TARGET", key + " 与 " + defaultKey + " 指定的目标不一致");
        }
        return value.isEmpty() ? defaultValue : value;
    }

    static MarketplaceTarget resolve(List<MarketplaceTarget> directory, JsonNode source, MarketplaceTarget fallback)
    {
        String cid = targetField(source, "cid", "defaultCid");
        String catalog = targetField(source, "catalog", "defaultCatalog");
        // Older query packs contain only SQL and intentionally use the first available Trino source.
        if (cid.isEmpty() && catalog.isEmpty() && !directory.isEmpty()) {
            return fallback != null ? fallback : directory.getFirst();
        }
        MarketplaceTarget match = null;
        for (MarketplaceTarget target : directory) {
            if (!cid.isEmpty() && !cid.equals(target.cid)) continue;
            if (!catalog.isEmpty() && !catalog.equals(target.catalog)) continue;
            if (match != null) {
                throw WorkspaceApiException.badRequest("AMBIGUOUS_QUERY_TARGET", "模板匹配到多个 Trino 目录，请指定唯一的数据源和目录");
            }
            match = target;
        }
        if (match == null) {
            throw WorkspaceApiException.badRequest("INVALID_QUERY_TARGET", "当前账号没有匹配模板的 Trino 目录");
        }
        return match;
    }

    void bindParts(List<MarketplaceTarget> directory, JsonNode parts, ArrayNode out)
    {
        for (JsonNode part : parts) {
            // A component with its own catalog must never inherit an unrelated default cid.
            MarketplaceTarget target = resolve(directory, part, this);
            ObjectNode copy = part.deepCopy();
            copy.put("cid", target.cid).put("catalog", target.catalog).put("engine", "TRINO");
            out.add(copy);
        }
    }
}
