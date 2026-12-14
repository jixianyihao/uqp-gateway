package io.uqp.workspace.domain.ml;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.support.ResourceAclService;
import org.jdbi.v3.core.Jdbi;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.uqp.workspace.support.StoreSupport.*;

/**
 * Tenant-isolated repository for ML Lifecycle assets: Experiments/Runs, Feature Tables, Models/Versions, and Serving Endpoints/Logs.
 */
public final class MlStore
{
    private final Jdbi jdbi;
    private final ResourceAclService acl;

    public MlStore(Jdbi jdbi)
    {
        this.jdbi = jdbi;
        this.acl = new ResourceAclService(jdbi);
    }

    /* ==================== Experiments & Runs ==================== */

    public List<Map<String, Object>> listExperiments(AuthenticatedUser user)
    {
        return acl.visible(user, "experiment", listExperiments(user.tenant()));
    }

    public List<Map<String, Object>> listExperiments(String tenant)
    {
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT e.*, (SELECT COUNT(*) FROM ws_ml_run r WHERE r.experiment_id = e.id) AS run_count
                        FROM ws_ml_experiment e WHERE e.tenant = :t ORDER BY e.updated_at DESC
                        """)
                .bind("t", tenant).mapToMap().list().stream().map(MlStore::experimentRow).toList());
    }

    public Map<String, Object> requireExperiment(AuthenticatedUser user, String id, String permission)
    {
        Map<String, Object> exp = getExperiment(user.tenant(), id);
        acl.requireAccess(user, "experiment", id, permission);
        return exp;
    }

    public Map<String, Object> getExperiment(String tenant, String id)
    {
        return jdbi.withHandle(h -> {
            Map<String, Object> exp = h.createQuery("SELECT * FROM ws_ml_experiment WHERE id = :id AND tenant = :t")
                    .bind("id", id).bind("t", tenant).mapToMap().findOne().map(MlStore::experimentRow)
                    .orElseThrow(() -> WorkspaceApiException.notFound("实验不存在或不属于当前租户"));
            List<Map<String, Object>> runs = h.createQuery(
                            "SELECT * FROM ws_ml_run WHERE experiment_id = :eid AND tenant = :t ORDER BY started_at DESC LIMIT 200")
                    .bind("eid", id).bind("t", tenant).mapToMap().list().stream().map(MlStore::mlRunRow).toList();
            exp.put("runs", runs);
            return exp;
        });
    }

    public Map<String, Object> createExperiment(String tenant, String owner, JsonNode body)
    {
        String name = requireName(body.path("name").asText(""), "实验名称");
        String id = newId("exp");
        Instant now = Instant.now();
        jdbi.useHandle(h -> h.createUpdate("""
                        INSERT INTO ws_ml_experiment (id, tenant, name, exp_type, description, artifact_location, owner, favorite, tags_json, created_at, updated_at)
                        VALUES (:id, :t, :name, :type, :desc, :art, :owner, :fav, :tags, :now, :now)
                        """)
                .bind("id", id).bind("t", tenant).bind("name", name)
                .bind("type", nonBlank(body.path("expType").asText(""), "ML").toUpperCase())
                .bind("desc", body.path("description").asText(""))
                .bind("art", nonBlank(body.path("artifactLocation").asText(""), "s3://uqp-ml-artifacts/" + tenant + "/" + id))
                .bind("owner", owner).bind("fav", body.path("favorite").asBoolean(false))
                .bind("tags", toJsonObject(body.get("tags"))).bind("now", ts(now)).execute());
        return getExperiment(tenant, id);
    }

    public Map<String, Object> updateExperiment(AuthenticatedUser user, String id, JsonNode body)
    {
        acl.requireAccess(user, "experiment", id, "EDITOR");
        return updateExperiment(user.tenant(), id, body);
    }

    public Map<String, Object> updateExperiment(String tenant, String id, JsonNode body)
    {
        Instant now = Instant.now();
        jdbi.useHandle(h -> {
            requireExists(h, "ws_ml_experiment", id, tenant, "实验不存在或不属于当前租户");
            h.createUpdate("""
                            UPDATE ws_ml_experiment SET
                              name = COALESCE(:name, name),
                              description = COALESCE(:desc, description),
                              favorite = COALESCE(:fav, favorite),
                              tags_json = COALESCE(:tags, tags_json),
                              updated_at = :now
                            WHERE id = :id AND tenant = :t
                            """)
                    .bind("name", body.has("name") ? requireName(body.path("name").asText(""), "实验名称") : null)
                    .bind("desc", body.has("description") ? body.path("description").asText("") : null)
                    .bind("fav", body.has("favorite") ? body.path("favorite").asBoolean() : null)
                    .bind("tags", body.has("tags") ? toJsonObject(body.get("tags")) : null)
                    .bind("now", ts(now)).bind("id", id).bind("t", tenant).execute();
        });
        return getExperiment(tenant, id);
    }

    public Map<String, Object> logMlRun(AuthenticatedUser user, String experimentId, JsonNode body)
    {
        acl.requireAccess(user, "experiment", experimentId, "EDITOR");
        return logMlRun(user.tenant(), user.account(), experimentId, body);
    }

    public Map<String, Object> logMlRun(String tenant, String owner, String experimentId, JsonNode body)
    {
        String runId = newId("mlr");
        Instant now = Instant.now();
        jdbi.useTransaction(h -> {
            requireExists(h, "ws_ml_experiment", experimentId, tenant, "实验不存在或不属于当前租户");
            h.createUpdate("""
                            INSERT INTO ws_ml_run (id, experiment_id, tenant, run_name, owner, status, params_json, metrics_json, tags_json, artifact_uri, duration_ms, started_at, finished_at)
                            VALUES (:id, :eid, :t, :rname, :owner, :st, :params, :metrics, :tags, :uri, :dur, :now, :now)
                            """)
                    .bind("id", runId).bind("eid", experimentId).bind("t", tenant)
                    .bind("rname", nonBlank(body.path("runName").asText(""), "run-" + runId.substring(4, 10)))
                    .bind("owner", owner)
                    .bind("st", nonBlank(body.path("status").asText(""), "FINISHED").toUpperCase())
                    .bind("params", toJsonObject(body.get("params")))
                    .bind("metrics", toJsonObject(body.get("metrics")))
                    .bind("tags", toJsonObject(body.get("tags")))
                    .bind("uri", body.path("artifactUri").asText(""))
                    .bind("dur", Math.max(0L, body.path("durationMs").asLong(0L)))
                    .bind("now", ts(now)).execute();
            h.createUpdate("UPDATE ws_ml_experiment SET updated_at = :now WHERE id = :eid AND tenant = :t")
                    .bind("now", ts(now)).bind("eid", experimentId).bind("t", tenant).execute();
        });
        return getExperiment(tenant, experimentId);
    }

    public void deleteExperiment(AuthenticatedUser user, String id)
    {
        acl.requireAccess(user, "experiment", id, "OWNER");
        deleteExperiment(user.tenant(), id);
    }

    public void deleteExperiment(String tenant, String id)
    {
        jdbi.useTransaction(h -> {
            h.createUpdate("DELETE FROM ws_acl WHERE tenant = :t AND resource_kind = 'experiment' AND resource_id = :id")
                    .bind("t", tenant).bind("id", id).execute();
            int n = h.createUpdate("DELETE FROM ws_ml_experiment WHERE id = :id AND tenant = :t")
                    .bind("id", id).bind("t", tenant).execute();
            if (n == 0) {
                throw WorkspaceApiException.notFound("实验不存在或不属于当前租户");
            }
        });
    }

    /* ==================== Feature Tables ==================== */

    public List<Map<String, Object>> listFeatureTables(AuthenticatedUser user)
    {
        return acl.visible(user, "feature", jdbi.withHandle(h -> h.createQuery(
                        "SELECT * FROM ws_feature_table WHERE tenant = :t ORDER BY updated_at DESC")
                .bind("t", user.tenant()).mapToMap().map(MlStore::featureRow).list()));
    }

    public Map<String, Object> requireFeature(AuthenticatedUser user, String id, String permission)
    {
        Map<String, Object> feature = getFeatureTable(user.tenant(), id);
        acl.requireAccess(user, "feature", id, permission);
        return feature;
    }

    private Map<String, Object> getFeatureTable(String tenant, String id)
    {
        return jdbi.withHandle(h -> h.createQuery("SELECT * FROM ws_feature_table WHERE id = :id AND tenant = :t")
                .bind("id", id).bind("t", tenant).mapToMap().findOne().map(MlStore::featureRow)
                .orElseThrow(() -> WorkspaceApiException.notFound("特征表不存在或不属于当前租户")));
    }

    public Map<String, Object> createFeatureTable(String tenant, String owner, JsonNode body)
    {
        String name = requireName(body.path("name").asText(""), "特征表名称");
        String cid = body.path("cid").asText("").trim();
        String table = body.path("tableName").asText("").trim();
        if (cid.isEmpty() || table.isEmpty()) {
            throw WorkspaceApiException.badRequest("INVALID_FEATURE_TABLE", "请绑定真实数据源编号（cid）与目标数据表名");
        }
        String id = newId("ft");
        Instant now = Instant.now();
        jdbi.useHandle(h -> h.createUpdate("""
                        INSERT INTO ws_feature_table (id, tenant, name, description, owner, cid, engine, catalog, schema_name, table_name,
                                                      primary_keys_json, timestamp_col, features_json, online_store, comment, tags_json, created_at, updated_at)
                        VALUES (:id, :t, :name, :desc, :owner, :cid, :eng, :cat, :sch, :tbl, :pks, :tscol, :feats, :os, :cmt, :tags, :now, :now)
                        """)
                .bind("id", id).bind("t", tenant).bind("name", name)
                .bind("desc", body.path("description").asText("")).bind("owner", owner)
                .bind("cid", cid).bind("eng", nonBlank(body.path("engine").asText(""), "TRINO").toUpperCase())
                .bind("cat", body.path("catalog").asText("")).bind("sch", body.path("schema").asText("")).bind("tbl", table)
                .bind("pks", toJsonArray(body.get("primaryKeys")))
                .bind("tscol", body.path("timestampCol").asText(""))
                .bind("feats", toJsonArray(body.get("features")))
                .bind("os", nonBlank(body.path("onlineStore").asText(""), "未启用"))
                .bind("cmt", body.path("comment").asText(""))
                .bind("tags", toJsonArray(body.get("tags"))).bind("now", ts(now)).execute());
        return getFeatureTable(tenant, id);
    }

    public Map<String, Object> updateFeatureTable(AuthenticatedUser user, String id, JsonNode body)
    {
        requireFeature(user, id, "EDITOR");
        String tenant = user.tenant();
        Instant now = Instant.now();
        jdbi.useHandle(h -> {
            requireExists(h, "ws_feature_table", id, tenant, "特征表不存在或不属于当前租户");
            h.createUpdate("""
                            UPDATE ws_feature_table SET
                              description = COALESCE(:desc, description),
                              comment = COALESCE(:cmt, comment),
                              online_store = COALESCE(:os, online_store),
                              primary_keys_json = COALESCE(:pks, primary_keys_json),
                              features_json = COALESCE(:feats, features_json),
                              tags_json = COALESCE(:tags, tags_json),
                              updated_at = :now
                            WHERE id = :id AND tenant = :t
                            """)
                    .bind("desc", body.has("description") ? body.path("description").asText("") : null)
                    .bind("cmt", body.has("comment") ? body.path("comment").asText("") : null)
                    .bind("os", body.has("onlineStore") ? body.path("onlineStore").asText("") : null)
                    .bind("pks", body.has("primaryKeys") ? toJsonArray(body.get("primaryKeys")) : null)
                    .bind("feats", body.has("features") ? toJsonArray(body.get("features")) : null)
                    .bind("tags", body.has("tags") ? toJsonArray(body.get("tags")) : null)
                    .bind("now", ts(now)).bind("id", id).bind("t", tenant).execute();
        });
        return getFeatureTable(tenant, id);
    }

    public Map<String, Object> featureProfileResponse(AuthenticatedUser user, String id, Map<String, Object> profile)
    {
        Map<String, Object> response = requireFeature(user, id, "VIEWER");
        Instant now = Instant.now();
        jdbi.useHandle(h -> h.createUpdate(
                        "UPDATE ws_feature_table SET last_profiled_at = :now, updated_at = :now WHERE id = :id AND tenant = :t")
                .bind("now", ts(now)).bind("id", id).bind("t", user.tenant()).execute());
        response.put("lastProfiledAt", now);
        response.put("updatedAt", now);
        response.put("lastProfile", profile);
        return response;
    }

    public void deleteFeatureTable(AuthenticatedUser user, String id)
    {
        requireFeature(user, id, "OWNER");
        deleteById(jdbi, "ws_feature_table", user.tenant(), id, "特征表不存在或不属于当前租户");
    }

    /* ==================== Registered Models & Versions ==================== */

    public List<Map<String, Object>> listModels(AuthenticatedUser user)
    {
        return acl.visible(user, "model", listModels(user.tenant()));
    }

    public List<Map<String, Object>> listModels(String tenant)
    {
        return jdbi.withHandle(h -> h.createQuery("SELECT * FROM ws_registered_model WHERE tenant = :t ORDER BY updated_at DESC")
                .bind("t", tenant).mapToMap().list().stream().map(MlStore::modelRow).toList());
    }

    public Map<String, Object> requireModel(AuthenticatedUser user, String id, String permission)
    {
        Map<String, Object> model = getModel(user.tenant(), id);
        acl.requireAccess(user, "model", id, permission);
        return model;
    }

    public Map<String, Object> getModel(String tenant, String id)
    {
        return jdbi.withHandle(h -> {
            Map<String, Object> model = h.createQuery("SELECT * FROM ws_registered_model WHERE id = :id AND tenant = :t")
                    .bind("id", id).bind("t", tenant).mapToMap().findOne().map(MlStore::modelRow)
                    .orElseThrow(() -> WorkspaceApiException.notFound("注册模型不存在或不属于当前租户"));
            List<Map<String, Object>> versions = h.createQuery(
                            "SELECT * FROM ws_model_version WHERE model_id = :mid AND tenant = :t ORDER BY version_num DESC")
                    .bind("mid", id).bind("t", tenant).mapToMap().list().stream().map(MlStore::modelVersionRow).toList();
            model.put("versions", versions);
            return model;
        });
    }

    public Map<String, Object> createModel(String tenant, String owner, JsonNode body)
    {
        String name = requireName(body.path("name").asText(""), "模型名称");
        String id = newId("mdl");
        Instant now = Instant.now();
        jdbi.useTransaction(h -> {
            int dup = h.createQuery("SELECT COUNT(*) FROM ws_registered_model WHERE tenant = :t AND name = :n")
                    .bind("t", tenant).bind("n", name).mapTo(Integer.class).one();
            if (dup > 0) {
                throw new WorkspaceApiException(409, "MODEL_EXISTS", "同租户下已存在同名模型：" + name);
            }
            h.createUpdate("""
                            INSERT INTO ws_registered_model (id, tenant, name, description, owner, domain, certified, deprecated, favorite, registry_scope, aliases_json, framework, tags_json, latest_version, created_at, updated_at)
                            VALUES (:id, :t, :name, :desc, :owner, :dom, :cert, :dep, :fav, :scope, :aliases, :fw, :tags, 1, :now, :now)
                            """)
                    .bind("id", id).bind("t", tenant).bind("name", name)
                    .bind("desc", body.path("description").asText("")).bind("owner", owner)
                    .bind("dom", body.path("domain").asText(""))
                    .bind("cert", body.path("certified").asBoolean(false))
                    .bind("dep", body.path("deprecated").asBoolean(false))
                    .bind("fav", body.path("favorite").asBoolean(false))
                    .bind("scope", nonBlank(body.path("registryScope").asText(""), "CATALOG").toUpperCase())
                    .bind("aliases", toJsonArray(body.get("aliases")))
                    .bind("fw", nonBlank(body.path("framework").asText(""), "PyTorch"))
                    .bind("tags", toJsonArray(body.get("tags"))).bind("now", ts(now)).execute();
            h.createUpdate("""
                            INSERT INTO ws_model_version (id, model_id, tenant, version_num, stage, source_run_id, artifact_uri, metrics_json, description, created_by, created_at, updated_at)
                            VALUES (:vid, :mid, :t, 1, :st, :runId, :uri, :metrics, :desc, :by, :now, :now)
                            """)
                    .bind("vid", newId("mver")).bind("mid", id).bind("t", tenant)
                    .bind("st", nonBlank(body.path("stage").asText(""), "DEVELOPMENT").toUpperCase())
                    .bind("runId", blankToNull(body.path("sourceRunId").asText("")))
                    .bind("uri", nonBlank(body.path("artifactUri").asText(""), "s3://uqp-models/" + tenant + "/" + name + "/v1"))
                    .bind("metrics", toJsonObject(body.get("metrics")))
                    .bind("desc", nonBlank(body.path("versionDescription").asText(""), "初始注册版本 v1"))
                    .bind("by", owner).bind("now", ts(now)).execute();
        });
        return getModel(tenant, id);
    }

    public Map<String, Object> updateModel(AuthenticatedUser user, String id, JsonNode body)
    {
        acl.requireAccess(user, "model", id, "EDITOR");
        return updateModel(user.tenant(), id, body);
    }

    public Map<String, Object> updateModel(String tenant, String id, JsonNode body)
    {
        Instant now = Instant.now();
        jdbi.useHandle(h -> {
            requireExists(h, "ws_registered_model", id, tenant, "注册模型不存在或不属于当前租户");
            h.createUpdate("""
                            UPDATE ws_registered_model SET
                              description = COALESCE(:desc, description),
                              domain = COALESCE(:dom, domain),
                              certified = COALESCE(:cert, certified),
                              deprecated = COALESCE(:dep, deprecated),
                              favorite = COALESCE(:fav, favorite),
                              aliases_json = COALESCE(:aliases, aliases_json),
                              tags_json = COALESCE(:tags, tags_json),
                              updated_at = :now
                            WHERE id = :id AND tenant = :t
                            """)
                    .bind("desc", body.has("description") ? body.path("description").asText("") : null)
                    .bind("dom", body.has("domain") ? body.path("domain").asText("") : null)
                    .bind("cert", body.has("certified") ? body.path("certified").asBoolean() : null)
                    .bind("dep", body.has("deprecated") ? body.path("deprecated").asBoolean() : null)
                    .bind("fav", body.has("favorite") ? body.path("favorite").asBoolean() : null)
                    .bind("aliases", body.has("aliases") ? toJsonArray(body.get("aliases")) : null)
                    .bind("tags", body.has("tags") ? toJsonArray(body.get("tags")) : null)
                    .bind("now", ts(now)).bind("id", id).bind("t", tenant).execute();
        });
        return getModel(tenant, id);
    }

    public Map<String, Object> addModelVersion(AuthenticatedUser user, String modelId, JsonNode body)
    {
        acl.requireAccess(user, "model", modelId, "EDITOR");
        return addModelVersion(user.tenant(), user.account(), modelId, body);
    }

    public Map<String, Object> addModelVersion(String tenant, String owner, String modelId, JsonNode body)
    {
        Instant now = Instant.now();
        jdbi.useTransaction(h -> {
            int nextVer = h.createQuery("SELECT latest_version + 1 FROM ws_registered_model WHERE id = :id AND tenant = :t FOR UPDATE")
                    .bind("id", modelId).bind("t", tenant).mapTo(Integer.class).findOne()
                    .orElseThrow(() -> WorkspaceApiException.notFound("注册模型不存在或不属于当前租户"));
            h.createUpdate("""
                            INSERT INTO ws_model_version (id, model_id, tenant, version_num, stage, source_run_id, artifact_uri, metrics_json, description, created_by, created_at, updated_at)
                            VALUES (:vid, :mid, :t, :vn, :st, :runId, :uri, :metrics, :desc, :by, :now, :now)
                            """)
                    .bind("vid", newId("mver")).bind("mid", modelId).bind("t", tenant).bind("vn", nextVer)
                    .bind("st", nonBlank(body.path("stage").asText(""), "DEVELOPMENT").toUpperCase())
                    .bind("runId", blankToNull(body.path("sourceRunId").asText("")))
                    .bind("uri", body.path("artifactUri").asText(""))
                    .bind("metrics", toJsonObject(body.get("metrics")))
                    .bind("desc", body.path("description").asText("版本 v" + nextVer))
                    .bind("by", owner).bind("now", ts(now)).execute();
            h.createUpdate("UPDATE ws_registered_model SET latest_version = :vn, updated_at = :now WHERE id = :id AND tenant = :t")
                    .bind("vn", nextVer).bind("now", ts(now)).bind("id", modelId).bind("t", tenant).execute();
        });
        return getModel(tenant, modelId);
    }

    public Map<String, Object> transitionModelVersionStage(AuthenticatedUser user, String modelId, String versionId, String stage)
    {
        acl.requireAccess(user, "model", modelId, "EDITOR");
        return transitionModelVersionStage(user.tenant(), modelId, versionId, stage);
    }

    public Map<String, Object> transitionModelVersionStage(String tenant, String modelId, String versionId, String stage)
    {
        String st = nonBlank(stage, "DEVELOPMENT").toUpperCase();
        if (!List.of("DEVELOPMENT", "STAGING", "PRODUCTION", "ARCHIVED").contains(st)) {
            throw WorkspaceApiException.badRequest("INVALID_STAGE", "无效的模型阶段：" + stage);
        }
        Instant now = Instant.now();
        jdbi.useTransaction(h -> {
            int n = h.createUpdate("UPDATE ws_model_version SET stage = :st, updated_at = :now WHERE id = :vid AND model_id = :mid AND tenant = :t")
                    .bind("st", st).bind("now", ts(now)).bind("vid", versionId).bind("mid", modelId).bind("t", tenant).execute();
            if (n == 0) {
                throw WorkspaceApiException.notFound("模型版本不存在");
            }
            h.createUpdate("UPDATE ws_registered_model SET updated_at = :now WHERE id = :mid AND tenant = :t")
                    .bind("now", ts(now)).bind("mid", modelId).bind("t", tenant).execute();
        });
        return getModel(tenant, modelId);
    }

    public void deleteModel(AuthenticatedUser user, String id)
    {
        acl.requireAccess(user, "model", id, "OWNER");
        deleteModel(user.tenant(), id);
    }

    public void deleteModel(String tenant, String id)
    {
        jdbi.useTransaction(h -> {
            h.createUpdate("DELETE FROM ws_acl WHERE tenant = :t AND resource_kind = 'model' AND resource_id = :id")
                    .bind("t", tenant).bind("id", id).execute();
            int n = h.createUpdate("DELETE FROM ws_registered_model WHERE id = :id AND tenant = :t")
                    .bind("id", id).bind("t", tenant).execute();
            if (n == 0) {
                throw WorkspaceApiException.notFound("注册模型不存在或不属于当前租户");
            }
        });
    }

    /* ==================== Serving Endpoints & Logs ==================== */

    public List<Map<String, Object>> listServingEndpoints(AuthenticatedUser user)
    {
        return acl.visible(user, "serving_endpoint", listServingEndpoints(user.tenant()));
    }

    public List<Map<String, Object>> listServingEndpoints(String tenant)
    {
        return jdbi.withHandle(h -> h.createQuery("SELECT * FROM ws_serving_endpoint WHERE tenant = :t ORDER BY updated_at DESC")
                .bind("t", tenant).mapToMap().list().stream().map(MlStore::servingRow).toList());
    }

    public Map<String, Object> requireServingEndpointInternal(AuthenticatedUser user, String id, String permission)
    {
        acl.requireAccess(user, "serving_endpoint", id, permission);
        return getServingEndpointInternal(user.tenant(), id);
    }

    public Map<String, Object> getServingEndpointInternal(String tenant, String id)
    {
        return jdbi.withHandle(h -> h.createQuery("SELECT * FROM ws_serving_endpoint WHERE id = :id AND tenant = :t")
                .bind("id", id).bind("t", tenant).mapToMap().findOne()
                .orElseThrow(() -> WorkspaceApiException.notFound("模型在线服务端点不存在或不属于当前租户")));
    }

    public Map<String, Object> createServingEndpoint(String tenant, String owner, JsonNode body, String authHeaderEnc)
    {
        String name = requireName(body.path("name").asText(""), "在线服务名称");
        String targetUrl = body.path("targetUrl").asText("").trim();
        if (targetUrl.isEmpty()) {
            throw WorkspaceApiException.badRequest("EMPTY_TARGET_URL", "推理目标地址（targetUrl）不能为空");
        }
        String id = newId("srv");
        Instant now = Instant.now();
        jdbi.useHandle(h -> h.createUpdate("""
                        INSERT INTO ws_serving_endpoint (id, tenant, name, description, owner, model_id, model_name, model_version, target_url, traffic_pct, auth_header_enc, status, created_at, updated_at)
                        VALUES (:id, :t, :name, :desc, :owner, :mid, :mname, :mver, :url, :pct, :auth, 'READY', :now, :now)
                        """)
                .bind("id", id).bind("t", tenant).bind("name", name)
                .bind("desc", body.path("description").asText("")).bind("owner", owner)
                .bind("mid", blankToNull(body.path("modelId").asText("")))
                .bind("mname", body.path("modelName").asText(""))
                .bind("mver", body.hasNonNull("modelVersion") ? body.get("modelVersion").asInt() : null)
                .bind("url", targetUrl)
                .bind("pct", clamp(body.path("trafficPct").asInt(100), 0, 100))
                .bind("auth", authHeaderEnc).bind("now", ts(now)).execute());
        return servingRow(getServingEndpointInternal(tenant, id));
    }

    public void recordServingInvoke(String tenant, String endpointId, String account, int statusCode, long latencyMs,
            String reqPreview, String respPreview, String errorMessage)
    {
        Instant now = Instant.now();
        String epStatus = (statusCode >= 200 && statusCode < 400) ? "READY" : "DEGRADED";
        jdbi.useTransaction(h -> {
            h.createUpdate("""
                            INSERT INTO ws_serving_invoke_log (endpoint_id, tenant, account, status_code, latency_ms, request_preview, response_preview, error_message, created_at)
                            VALUES (:eid, :t, :acc, :sc, :ms, :req, :resp, :err, :now)
                            """)
                    .bind("eid", endpointId).bind("t", tenant).bind("acc", account).bind("sc", statusCode).bind("ms", latencyMs)
                    .bind("req", truncate(reqPreview, 2000)).bind("resp", truncate(respPreview, 4000))
                    .bind("err", errorMessage).bind("now", ts(now)).execute();
            h.createUpdate("""
                            UPDATE ws_serving_endpoint
                            SET status = :st, request_count = request_count + 1,
                                avg_latency_ms = CASE WHEN request_count = 0 THEN :ms ELSE (avg_latency_ms * 3 + :ms) / 4 END,
                                last_invoked_at = :now, updated_at = :now
                            WHERE id = :eid AND tenant = :t
                            """)
                    .bind("st", epStatus).bind("ms", latencyMs).bind("now", ts(now)).bind("eid", endpointId).bind("t", tenant).execute();
        });
    }

    public List<Map<String, Object>> listServingLogs(AuthenticatedUser user, String endpointId, int limit)
    {
        acl.requireAccess(user, "serving_endpoint", endpointId, "VIEWER");
        Map<String, Object> ep = getServingEndpointInternal(user.tenant(), endpointId);
        boolean canSeeMetadataForAll = io.uqp.workspace.support.RouteSupport.isTenantAdmin(user)
                || user.account().equals(ep.get("owner"));
        return jdbi.withHandle(h -> {
            String sql = canSeeMetadataForAll
                    ? "SELECT * FROM ws_serving_invoke_log WHERE endpoint_id = :eid AND tenant = :t ORDER BY created_at DESC LIMIT :lim"
                    : "SELECT * FROM ws_serving_invoke_log WHERE endpoint_id = :eid AND tenant = :t AND account = :acc ORDER BY created_at DESC LIMIT :lim";
            var q = h.createQuery(sql).bind("eid", endpointId).bind("t", user.tenant()).bind("lim", clamp(limit, 1, 100));
            if (!canSeeMetadataForAll) {
                q.bind("acc", user.account());
            }
            return q.mapToMap().list().stream().map(r -> {
                boolean own = user.account().equals(r.get("account"));
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", r.get("id"));
                m.put("endpointId", r.get("endpoint_id"));
                m.put("account", r.get("account"));
                m.put("statusCode", r.get("status_code"));
                m.put("latencyMs", r.get("latency_ms"));
                m.put("requestPreview", own ? r.get("request_preview") : "[redacted]");
                m.put("responsePreview", own ? r.get("response_preview") : "[redacted]");
                m.put("errorMessage", own ? r.get("error_message") : null);
                m.put("createdAt", toInstant(r.get("created_at")));
                return m;
            }).toList();
        });
    }

    public void deleteServingEndpoint(AuthenticatedUser user, String id)
    {
        acl.requireAccess(user, "serving_endpoint", id, "OWNER");
        deleteServingEndpoint(user.tenant(), id);
    }

    public void deleteServingEndpoint(String tenant, String id)
    {
        jdbi.useTransaction(h -> {
            h.createUpdate("DELETE FROM ws_acl WHERE tenant = :t AND resource_kind = 'serving_endpoint' AND resource_id = :id")
                    .bind("t", tenant).bind("id", id).execute();
            int n = h.createUpdate("DELETE FROM ws_serving_endpoint WHERE id = :id AND tenant = :t")
                    .bind("id", id).bind("t", tenant).execute();
            if (n == 0) {
                throw WorkspaceApiException.notFound("模型在线服务端点不存在或不属于当前租户");
            }
        });
    }

    /* ==================== Row Mappers ==================== */

    private static Map<String, Object> experimentRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("tenantId", r.get("tenant"));
        m.put("name", r.get("name"));
        m.put("expType", r.get("exp_type"));
        m.put("description", r.get("description"));
        m.put("artifactLocation", r.get("artifact_location"));
        m.put("owner", r.get("owner"));
        m.put("favorite", Boolean.TRUE.equals(r.get("favorite")));
        m.put("tags", parseJsonOr(r.get("tags_json"), Map.of()));
        if (r.containsKey("run_count")) m.put("runCount", num(r.get("run_count")));
        m.put("createdAt", toInstant(r.get("created_at")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }

    private static Map<String, Object> mlRunRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("experimentId", r.get("experiment_id"));
        m.put("runName", r.get("run_name"));
        m.put("owner", r.get("owner"));
        m.put("status", r.get("status"));
        m.put("params", parseJsonOr(r.get("params_json"), Map.of()));
        m.put("metrics", parseJsonOr(r.get("metrics_json"), Map.of()));
        m.put("tags", parseJsonOr(r.get("tags_json"), Map.of()));
        m.put("artifactUri", r.get("artifact_uri"));
        m.put("durationMs", r.get("duration_ms"));
        m.put("startedAt", toInstant(r.get("started_at")));
        m.put("finishedAt", toInstant(r.get("finished_at")));
        return m;
    }

    private static Map<String, Object> featureRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("tenantId", r.get("tenant"));
        m.put("name", r.get("name"));
        m.put("description", r.get("description"));
        m.put("owner", r.get("owner"));
        m.put("cid", r.get("cid"));
        m.put("engine", r.get("engine"));
        m.put("catalog", r.get("catalog"));
        m.put("schema", r.get("schema_name"));
        m.put("tableName", r.get("table_name"));
        m.put("primaryKeys", parseJsonOr(r.get("primary_keys_json"), List.of()));
        m.put("timestampCol", r.get("timestamp_col"));
        m.put("features", parseJsonOr(r.get("features_json"), List.of()));
        m.put("onlineStore", r.get("online_store"));
        m.put("comment", r.get("comment"));
        m.put("tags", parseJsonOr(r.get("tags_json"), List.of()));
        // Legacy rows may contain samples copied by a different principal.
        m.put("lastProfile", null);
        m.put("lastProfiledAt", toInstant(r.get("last_profiled_at")));
        m.put("createdAt", toInstant(r.get("created_at")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }

    private static Map<String, Object> modelRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("tenantId", r.get("tenant"));
        m.put("name", r.get("name"));
        m.put("description", r.get("description"));
        m.put("owner", r.get("owner"));
        m.put("domain", r.get("domain"));
        m.put("certified", Boolean.TRUE.equals(r.get("certified")));
        m.put("deprecated", Boolean.TRUE.equals(r.get("deprecated")));
        m.put("favorite", Boolean.TRUE.equals(r.get("favorite")));
        m.put("registryScope", r.get("registry_scope"));
        m.put("aliases", parseJsonOr(r.get("aliases_json"), List.of()));
        m.put("framework", r.get("framework"));
        m.put("tags", parseJsonOr(r.get("tags_json"), List.of()));
        m.put("latestVersion", r.get("latest_version"));
        m.put("createdAt", toInstant(r.get("created_at")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }

    private static Map<String, Object> modelVersionRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("modelId", r.get("model_id"));
        m.put("versionNum", r.get("version_num"));
        m.put("stage", r.get("stage"));
        m.put("sourceRunId", r.get("source_run_id"));
        m.put("artifactUri", r.get("artifact_uri"));
        m.put("metrics", parseJsonOr(r.get("metrics_json"), Map.of()));
        m.put("description", r.get("description"));
        m.put("createdBy", r.get("created_by"));
        m.put("createdAt", toInstant(r.get("created_at")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }

    public static Map<String, Object> servingRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("tenantId", r.get("tenant"));
        m.put("name", r.get("name"));
        m.put("description", r.get("description"));
        m.put("owner", r.get("owner"));
        m.put("modelId", r.get("model_id"));
        m.put("modelName", r.get("model_name"));
        m.put("modelVersion", r.get("model_version"));
        m.put("targetUrl", r.get("target_url"));
        m.put("trafficPct", r.get("traffic_pct"));
        m.put("hasAuthHeader", r.get("auth_header_enc") != null && !String.valueOf(r.get("auth_header_enc")).isBlank());
        m.put("status", r.get("status"));
        m.put("requestCount", r.get("request_count"));
        m.put("avgLatencyMs", r.get("avg_latency_ms"));
        m.put("lastInvokedAt", toInstant(r.get("last_invoked_at")));
        m.put("createdAt", toInstant(r.get("created_at")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }
}
