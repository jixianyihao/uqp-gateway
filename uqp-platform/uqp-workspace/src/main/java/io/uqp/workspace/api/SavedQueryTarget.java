package io.uqp.workspace.api;

import io.uqp.workspace.WorkspaceApiException;

import java.util.List;
import java.util.Map;

record SavedQueryTarget(String cid, String catalog)
{
    static SavedQueryTarget resolve(String cid, String catalog, List<Map<String, Object>> directory)
    {
        var matches = directory.stream()
                .filter(row -> "TRINO".equals(row.get("engine")))
                .filter(row -> row.get("cid") instanceof String id && !id.isBlank() && (cid.isBlank() || cid.equals(id)))
                .filter(row -> row.get("catalog") instanceof String name && !name.isBlank() && (catalog.isBlank() || catalog.equals(name)))
                .toList();
        if (matches.size() != 1 || (cid.isBlank() && catalog.isBlank())) {
            throw WorkspaceApiException.badRequest("AMBIGUOUS_QUERY_TARGET", "数据源不存在或匹配到多个目录，请指定唯一的 catalog");
        }
        return new SavedQueryTarget((String) matches.getFirst().get("cid"), (String) matches.getFirst().get("catalog"));
    }
}
