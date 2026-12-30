package io.uqp.workspace.domain.ml;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import io.uqp.workspace.gateway.TrinoStatementBridge.ColumnInfo;
import io.uqp.workspace.gateway.TrinoStatementBridge.ExecutionSession;
import io.uqp.workspace.support.OutboundUrlGuard;
import io.uqp.workspace.support.SqlSafetyGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.uqp.workspace.support.StoreSupport.nonBlank;
import static io.uqp.workspace.support.StoreSupport.str;

/**
 * Execution service for ML operations: live Feature Table profiling via gateway and Online Model Serving proxy calls.
 */
public final class MlService
{
    private static final Logger log = LoggerFactory.getLogger(MlService.class);

    private final MlStore store;
    private final WorkspaceAuth auth;
    private final TrinoStatementBridge bridge;
    private final HttpClient outboundHttp;

    public MlService(MlStore store, WorkspaceAuth auth, TrinoStatementBridge bridge, HttpClient outboundHttp)
    {
        this.store = store;
        this.auth = auth;
        this.bridge = bridge;
        this.outboundHttp = outboundHttp;
    }

    public Map<String, Object> profileFeatureTable(AuthenticatedUser user, String clientIp, String featureTableId)
    {
        Map<String, Object> ft = store.requireFeature(user, featureTableId, "VIEWER");
        String cid = str(ft.get("cid"));
        String engine = nonBlank(str(ft.get("engine")), "TRINO");
        String catalog = str(ft.get("catalog"));
        String schema = str(ft.get("schema"));
        String table = str(ft.get("tableName"));
        String fqn = SqlSafetyGuard.buildQualifiedTable(engine, catalog, schema, table);
        String ssoToken = auth.requireUserSsoToken(user);

        List<Map<String, Object>> cols = List.of();
        try {
            cols = bridge.listColumns(user.tenant(), user.account(), ssoToken, clientIp,
                    user.identity().dedicatedEndpoint(), cid, engine, catalog, schema, table);
        }
        catch (RuntimeException e) {
            log.debug("Feature columns probe skipped: {}", e.getMessage());
        }

        ExecutionSession countExec = bridge.executeSync(
                user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint(),
                null, "特征表画像:" + table, cid, engine, catalog, schema,
                "SELECT COUNT(*) AS row_count FROM " + fqn, true, 10, 25_000L);
        if (!"SUCCEEDED".equals(countExec.status)) {
            String err = countExec.error != null ? countExec.error.message() : "特征表统计查询失败";
            throw new WorkspaceApiException(502, "FEATURE_PROFILE_FAILED", err);
        }
        long totalRows = 0L;
        if (!countExec.previewRows.isEmpty() && !countExec.previewRows.getFirst().isEmpty()) {
            Object v = countExec.previewRows.getFirst().getFirst();
            totalRows = v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v));
        }

        Map<String, Object> preview = bridge.previewTable(
                ssoToken, clientIp, user.identity().dedicatedEndpoint(), cid, engine, catalog, schema, table, 50);
        @SuppressWarnings("unchecked")
        List<ColumnInfo> pCols = (List<ColumnInfo>) preview.getOrDefault("columns", List.of());
        @SuppressWarnings("unchecked")
        List<List<Object>> pRows = (List<List<Object>>) preview.getOrDefault("rows", List.of());

        List<Map<String, Object>> colStats = new ArrayList<>();
        for (int i = 0; i < pCols.size(); i++) {
            int nonNull = 0;
            Set<String> distinct = new LinkedHashSet<>();
            for (List<Object> row : pRows) {
                Object val = i < row.size() ? row.get(i) : null;
                if (val != null && !String.valueOf(val).isBlank()) {
                    nonNull++;
                    distinct.add(String.valueOf(val));
                }
            }
            double completeness = pRows.isEmpty() ? 100.0 : Math.round((nonNull * 1000.0) / pRows.size()) / 10.0;
            colStats.add(Map.of(
                    "name", pCols.get(i).name(),
                    "type", pCols.get(i).type(),
                    "sampleCompletenessPct", completeness,
                    "sampleDistinctCount", distinct.size()));
        }

        Map<String, Object> profile = new LinkedHashMap<>();
        profile.put("totalRows", totalRows);
        profile.put("columnCount", Math.max(cols.size(), pCols.size()));
        profile.put("sampleSize", pRows.size());
        profile.put("columnStats", colStats);
        profile.put("sampleRows", pRows.stream().limit(10).toList());
        return store.featureProfileResponse(user, featureTableId, profile);
    }

    public Map<String, Object> invokeServingEndpoint(AuthenticatedUser user, String endpointId, JsonNode payload)
    {
        Map<String, Object> ep = store.requireServingEndpointInternal(user, endpointId, "VIEWER");
        URI uri = OutboundUrlGuard.validate(str(ep.get("target_url")));
        String authHeader = auth.decryptSecret(str(ep.get("auth_header_enc")));
        String bodyStr = WorkspaceJson.write(payload == null ? Map.of() : payload);
        long t0 = System.currentTimeMillis();
        try {
            HttpRequest.Builder req = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(bodyStr, StandardCharsets.UTF_8));
            if (authHeader != null && !authHeader.isBlank()) {
                req.header("Authorization", authHeader);
            }
            HttpResponse<String> resp = outboundHttp.send(req.build(), HttpResponse.BodyHandlers.limiting(
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), 2L * 1024 * 1024));
            long ms = System.currentTimeMillis() - t0;
            store.recordServingInvoke(user.tenant(), endpointId, user.account(), resp.statusCode(), ms, bodyStr, resp.body(), null);
            return Map.of(
                    "statusCode", resp.statusCode(),
                    "latencyMs", ms,
                    "responseBody", resp.body(),
                    "endpoint", MlStore.servingRow(store.getServingEndpointInternal(user.tenant(), endpointId)));
        }
        catch (Exception e) {
            long ms = System.currentTimeMillis() - t0;
            store.recordServingInvoke(user.tenant(), endpointId, user.account(), 502, ms, bodyStr, "", e.getMessage());
            return Map.of(
                    "statusCode", 502,
                    "latencyMs", ms,
                    "responseBody", "",
                    "error", "推理服务连接失败：" + e.getMessage(),
                    "endpoint", MlStore.servingRow(store.getServingEndpointInternal(user.tenant(), endpointId)));
        }
    }
}
