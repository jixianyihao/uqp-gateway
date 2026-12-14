package io.uqp.workspace.domain.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.support.ResourceAclService;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.uqp.workspace.support.StoreSupport.*;

/**
 * Shared analytics definitions. Result rows, errors and prior evaluations are not part of an asset definition.
 */
public final class AnalyticsStore
{
    private final Jdbi jdbi;
    private final ResourceAclService acl;

    public AnalyticsStore(Jdbi jdbi)
    {
        this.jdbi = jdbi;
        this.acl = new ResourceAclService(jdbi);
    }

    ResourceAclService acl()
    {
        return acl;
    }

    Map<String, Object> requireVisible(AuthenticatedUser user, String kind, Map<String, Object> definition)
    {
        var visible = acl.visible(user, kind, List.of(definition));
        if (visible.isEmpty()) {
            throw WorkspaceApiException.forbidden("RESOURCE_FORBIDDEN", "无权访问该资源");
        }
        return publicDefinition(kind, visible.getFirst());
    }

    private static Map<String, Object> publicDefinition(String kind, Map<String, Object> asset)
    {
        // A webhook URL may contain credentials. Viewers cannot configure or invoke the callback.
        if ("alert".equals(kind) && !Boolean.TRUE.equals(asset.get("canEdit"))) {
            asset.put("webhookUrl", "");
        }
        return asset;
    }

    /* ==================== Notebooks ==================== */

    public List<Map<String, Object>> listNotebooks(AuthenticatedUser user)
    {
        return acl.visible(user, "notebook", listNotebooks(user.tenant()));
    }

    private List<Map<String, Object>> listNotebooks(String tenant)
    {
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT n.*, (SELECT COUNT(*) FROM ws_notebook_cell c WHERE c.notebook_id = n.id AND c.tenant = n.tenant) AS cell_count
                        FROM ws_notebook n WHERE n.tenant = :t ORDER BY n.updated_at DESC
                        """)
                .bind("t", tenant).mapToMap().list().stream().map(AnalyticsStore::notebookRow).toList());
    }

    public Map<String, Object> getNotebook(String tenant, String id)
    {
        return jdbi.withHandle(h -> {
            Map<String, Object> nb = h.createQuery("SELECT * FROM ws_notebook WHERE id = :id AND tenant = :t")
                    .bind("id", id).bind("t", tenant).mapToMap().findOne()
                    .map(AnalyticsStore::notebookRow)
                    .orElseThrow(() -> WorkspaceApiException.notFound("笔记本不存在或不属于当前租户"));
            List<Map<String, Object>> cells = h.createQuery(
                            """
                            SELECT id, notebook_id, position, cell_type, title, content, cid, engine, catalog, schema_name, read_only, updated_at
                            FROM ws_notebook_cell WHERE notebook_id = :nb AND tenant = :t ORDER BY position ASC
                            """)
                    .bind("nb", id).bind("t", tenant).mapToMap().list().stream().map(AnalyticsStore::cellRow).toList();
            nb.put("cells", cells);
            return nb;
        });
    }

    public Map<String, Object> createNotebook(String tenant, String owner, JsonNode body)
    {
        String name = requireName(body.path("name").asText(""), "笔记本名称");
        String id = newId("nb");
        Instant now = Instant.now();
        String cid = body.path("defaultCid").asText("");
        String engine = nonBlank(body.path("defaultEngine").asText(""), "TRINO").toUpperCase();
        String catalog = body.path("defaultCatalog").asText("");
        String schema = body.path("defaultSchema").asText("");
        jdbi.useTransaction(h -> {
            h.createUpdate("""
                            INSERT INTO ws_notebook (id, tenant, folder_id, name, description, default_cid, default_engine, default_catalog, default_schema, owner, tags_json, created_at, updated_at)
                            VALUES (:id, :t, :fid, :name, :desc, :cid, :eng, :cat, :sch, :owner, :tags, :now, :now)
                            """)
                    .bind("id", id).bind("t", tenant)
                    .bind("fid", blankToNull(body.path("folderId").asText("")))
                    .bind("name", name).bind("desc", body.path("description").asText(""))
                    .bind("cid", blankToNull(cid)).bind("eng", engine).bind("cat", catalog).bind("sch", schema)
                    .bind("owner", owner).bind("tags", toJsonArray(body.get("tags"))).bind("now", ts(now)).execute();
            JsonNode cells = body.get("cells");
            if (cells != null && cells.isArray() && !cells.isEmpty()) {
                int pos = 0;
                for (JsonNode c : cells) insertCell(h, id, tenant, pos++, c, cid, engine, catalog, schema, now, java.util.Set.of());
            }
            else {
                h.createUpdate("""
                                INSERT INTO ws_notebook_cell (id, notebook_id, tenant, position, cell_type, title, content, cid, engine, catalog, schema_name, read_only, updated_at)
                                VALUES (:id, :nb, :t, 0, 'MARKDOWN', '分析说明', :md, NULL, NULL, '', '', TRUE, :now),
                                       (:id2, :nb, :t, 1, 'SQL', '查询单元 1', :sql, :cid, :eng, :cat, :sch, TRUE, :now)
                                """)
                        .bind("id", newId("cell")).bind("id2", newId("cell")).bind("nb", id).bind("t", tenant)
                        .bind("md", "### " + name + "\n在此记录分析背景、统计口径与结论。")
                        .bind("sql", "SELECT 1 AS ok")
                        .bind("cid", blankToNull(cid)).bind("eng", engine).bind("cat", catalog).bind("sch", schema)
                        .bind("now", ts(now)).execute();
            }
        });
        return getNotebook(tenant, id);
    }

    public Map<String, Object> updateNotebook(String tenant, String id, JsonNode body)
    {
        Instant now = Instant.now();
        jdbi.useTransaction(h -> {
            requireExists(h, "ws_notebook", id, tenant, "笔记本不存在或不属于当前租户");
            if (body.has("name") || body.has("description") || body.has("defaultCid") || body.has("defaultEngine")
                    || body.has("defaultCatalog") || body.has("defaultSchema") || body.has("tags")) {
                h.createUpdate("""
                                UPDATE ws_notebook SET
                                  name = COALESCE(:name, name),
                                  description = COALESCE(:desc, description),
                                  default_cid = COALESCE(:cid, default_cid),
                                  default_engine = COALESCE(:eng, default_engine),
                                  default_catalog = COALESCE(:cat, default_catalog),
                                  default_schema = COALESCE(:sch, default_schema),
                                  tags_json = COALESCE(:tags, tags_json),
                                  updated_at = :now
                                WHERE id = :id AND tenant = :t
                                """)
                        .bind("name", body.has("name") ? requireName(body.path("name").asText(""), "笔记本名称") : null)
                        .bind("desc", body.has("description") ? body.path("description").asText("") : null)
                        .bind("cid", body.has("defaultCid") ? body.path("defaultCid").asText("") : null)
                        .bind("eng", body.has("defaultEngine") ? body.path("defaultEngine").asText("TRINO").toUpperCase() : null)
                        .bind("cat", body.has("defaultCatalog") ? body.path("defaultCatalog").asText("") : null)
                        .bind("sch", body.has("defaultSchema") ? body.path("defaultSchema").asText("") : null)
                        .bind("tags", body.has("tags") ? toJsonArray(body.get("tags")) : null)
                        .bind("now", ts(now)).bind("id", id).bind("t", tenant).execute();
            }
            JsonNode cells = body.get("cells");
            if (cells != null && cells.isArray()) {
                java.util.Set<String> ownIds = new java.util.HashSet<>(h.createQuery(
                                "SELECT id FROM ws_notebook_cell WHERE notebook_id = :nb AND tenant = :t")
                        .bind("nb", id).bind("t", tenant).mapTo(String.class).list());
                h.createUpdate("DELETE FROM ws_notebook_cell WHERE notebook_id = :nb AND tenant = :t")
                        .bind("nb", id).bind("t", tenant).execute();
                int pos = 0;
                for (JsonNode c : cells) {
                    insertCell(h, id, tenant, pos++, c, body.path("defaultCid").asText(""), body.path("defaultEngine").asText("TRINO"),
                            body.path("defaultCatalog").asText(""), body.path("defaultSchema").asText(""), now, ownIds);
                }
            }
        });
        return getNotebook(tenant, id);
    }

    public void deleteNotebook(String tenant, String id)
    {
        deleteById(jdbi, "ws_notebook", tenant, id, "笔记本不存在或不属于当前租户");
    }

    private static void insertCell(Handle h, String nbId, String tenant, int pos, JsonNode c,
            String defCid, String defEng, String defCat, String defSch, Instant now, java.util.Set<String> reusableIds)
    {
        String requested = c.path("id").asText("").trim();
        String cellId = (!requested.isEmpty() && !reusableIds.isEmpty() && reusableIds.remove(requested)) ? requested : newId("cell");
        String type = "MARKDOWN".equalsIgnoreCase(c.path("cellType").asText("SQL")) ? "MARKDOWN" : "SQL";
        h.createUpdate("""
                        INSERT INTO ws_notebook_cell (id, notebook_id, tenant, position, cell_type, title, content, cid, engine, catalog, schema_name, read_only, updated_at)
                        VALUES (:id, :nb, :t, :pos, :type, :title, :content, :cid, :eng, :cat, :sch, :ro, :now)
                        """)
                .bind("id", cellId).bind("nb", nbId).bind("t", tenant).bind("pos", pos)
                .bind("type", type).bind("title", c.path("title").asText(""))
                .bind("content", c.path("content").asText(""))
                .bind("cid", blankToNull(nonBlank(c.path("cid").asText(""), defCid)))
                .bind("eng", nonBlank(c.path("engine").asText(""), defEng).toUpperCase())
                .bind("cat", nonBlank(c.path("catalog").asText(""), defCat))
                .bind("sch", nonBlank(c.path("schema").asText(""), defSch))
                .bind("ro", c.path("readOnly").asBoolean(true))
                .bind("now", ts(now)).execute();
    }

    /* ==================== Dashboards ==================== */

    public List<Map<String, Object>> listDashboards(AuthenticatedUser user)
    {
        return acl.visible(user, "dashboard", listDashboards(user.tenant()));
    }

    private List<Map<String, Object>> listDashboards(String tenant)
    {
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT d.*, (SELECT COUNT(*) FROM ws_dashboard_widget w WHERE w.dashboard_id = d.id AND w.tenant = d.tenant) AS widget_count
                        FROM ws_dashboard d WHERE d.tenant = :t ORDER BY d.updated_at DESC
                        """)
                .bind("t", tenant).mapToMap().list().stream().map(AnalyticsStore::dashboardRow).toList());
    }

    public Map<String, Object> getDashboard(String tenant, String id)
    {
        return jdbi.withHandle(h -> {
            Map<String, Object> db = h.createQuery("SELECT * FROM ws_dashboard WHERE id = :id AND tenant = :t")
                    .bind("id", id).bind("t", tenant).mapToMap().findOne()
                    .map(AnalyticsStore::dashboardRow)
                    .orElseThrow(() -> WorkspaceApiException.notFound("仪表板不存在或不属于当前租户"));
            List<Map<String, Object>> widgets = h.createQuery(
                            """
                            SELECT id, dashboard_id, title, widget_type, position, col_span, query_id, sql_text, cid, engine,
                                   catalog, schema_name, config_json, markdown_text
                            FROM ws_dashboard_widget WHERE dashboard_id = :d AND tenant = :t ORDER BY position ASC
                            """)
                    .bind("d", id).bind("t", tenant).mapToMap().list().stream().map(AnalyticsStore::widgetRow).toList();
            db.put("widgets", widgets);
            return db;
        });
    }

    public Map<String, Object> createDashboard(String tenant, String owner, JsonNode body)
    {
        String name = requireName(body.path("name").asText(""), "仪表板名称");
        String id = newId("dash");
        Instant now = Instant.now();
        jdbi.useTransaction(h -> {
            h.createUpdate("""
                            INSERT INTO ws_dashboard (id, tenant, name, description, owner, domain, certified, deprecated, favorite, published, refresh_cron, tags_json, created_at, updated_at)
                            VALUES (:id, :t, :name, :desc, :owner, :dom, :cert, :dep, :fav, :pub, :cron, :tags, :now, :now)
                            """)
                    .bind("id", id).bind("t", tenant).bind("name", name)
                    .bind("desc", body.path("description").asText("")).bind("owner", owner)
                    .bind("dom", body.path("domain").asText(""))
                    .bind("cert", body.path("certified").asBoolean(false))
                    .bind("dep", body.path("deprecated").asBoolean(false))
                    .bind("fav", body.path("favorite").asBoolean(false))
                    .bind("pub", body.path("published").asBoolean(false))
                    .bind("cron", body.path("refreshCron").asText(""))
                    .bind("tags", toJsonArray(body.get("tags"))).bind("now", ts(now)).execute();
            JsonNode widgets = body.get("widgets");
            if (widgets != null && widgets.isArray()) {
                int pos = 0;
                for (JsonNode w : widgets) insertWidget(h, id, tenant, pos++, w, now, java.util.Set.of());
            }
        });
        return getDashboard(tenant, id);
    }

    public Map<String, Object> updateDashboard(String tenant, String id, JsonNode body)
    {
        Instant now = Instant.now();
        jdbi.useTransaction(h -> {
            requireExists(h, "ws_dashboard", id, tenant, "仪表板不存在或不属于当前租户");
            h.createUpdate("""
                            UPDATE ws_dashboard SET
                              name = COALESCE(:name, name),
                              description = COALESCE(:desc, description),
                              domain = COALESCE(:dom, domain),
                              certified = COALESCE(:cert, certified),
                              deprecated = COALESCE(:dep, deprecated),
                              favorite = COALESCE(:fav, favorite),
                              published = COALESCE(:pub, published),
                              refresh_cron = COALESCE(:cron, refresh_cron),
                              tags_json = COALESCE(:tags, tags_json),
                              updated_at = :now
                            WHERE id = :id AND tenant = :t
                            """)
                    .bind("name", body.has("name") ? requireName(body.path("name").asText(""), "仪表板名称") : null)
                    .bind("desc", body.has("description") ? body.path("description").asText("") : null)
                    .bind("dom", body.has("domain") ? body.path("domain").asText("") : null)
                    .bind("cert", body.has("certified") ? body.path("certified").asBoolean() : null)
                    .bind("dep", body.has("deprecated") ? body.path("deprecated").asBoolean() : null)
                    .bind("fav", body.has("favorite") ? body.path("favorite").asBoolean() : null)
                    .bind("pub", body.has("published") ? body.path("published").asBoolean() : null)
                    .bind("cron", body.has("refreshCron") ? body.path("refreshCron").asText("") : null)
                    .bind("tags", body.has("tags") ? toJsonArray(body.get("tags")) : null)
                    .bind("now", ts(now)).bind("id", id).bind("t", tenant).execute();
            JsonNode widgets = body.get("widgets");
            if (widgets != null && widgets.isArray()) {
                java.util.Set<String> ownIds = new java.util.HashSet<>(h.createQuery(
                                "SELECT id FROM ws_dashboard_widget WHERE dashboard_id = :d AND tenant = :t")
                        .bind("d", id).bind("t", tenant).mapTo(String.class).list());
                h.createUpdate("DELETE FROM ws_dashboard_widget WHERE dashboard_id = :d AND tenant = :t")
                        .bind("d", id).bind("t", tenant).execute();
                int pos = 0;
                for (JsonNode w : widgets) insertWidget(h, id, tenant, pos++, w, now, ownIds);
            }
        });
        return getDashboard(tenant, id);
    }

    public Map<String, Object> addDashboardWidget(String tenant, String dashboardId, JsonNode w)
    {
        Instant now = Instant.now();
        jdbi.useTransaction(h -> {
            requireExists(h, "ws_dashboard", dashboardId, tenant, "仪表板不存在或不属于当前租户");
            int nextPos = h.createQuery("SELECT COALESCE(MAX(position), -1) + 1 FROM ws_dashboard_widget WHERE dashboard_id = :d")
                    .bind("d", dashboardId).mapTo(Integer.class).one();
            insertWidget(h, dashboardId, tenant, w.has("position") ? w.path("position").asInt(nextPos) : nextPos, w, now, java.util.Set.of());
            h.createUpdate("UPDATE ws_dashboard SET updated_at = :now WHERE id = :d AND tenant = :t")
                    .bind("now", ts(now)).bind("d", dashboardId).bind("t", tenant).execute();
        });
        return getDashboard(tenant, dashboardId);
    }

    public void deleteDashboardWidget(String tenant, String dashboardId, String widgetId)
    {
        jdbi.useHandle(h -> {
            int n = h.createUpdate("DELETE FROM ws_dashboard_widget WHERE id = :wid AND dashboard_id = :d AND tenant = :t")
                    .bind("wid", widgetId).bind("d", dashboardId).bind("t", tenant).execute();
            if (n == 0) throw WorkspaceApiException.notFound("仪表板组件不存在");
        });
    }

    public void deleteDashboard(String tenant, String id)
    {
        deleteById(jdbi, "ws_dashboard", tenant, id, "仪表板不存在或不属于当前租户");
    }

    private static void insertWidget(Handle h, String dashId, String tenant, int pos, JsonNode w, Instant now, java.util.Set<String> reusableIds)
    {
        String requested = w.path("id").asText("").trim();
        String widgetId = (!requested.isEmpty() && !reusableIds.isEmpty() && reusableIds.remove(requested)) ? requested : newId("wdg");
        h.createUpdate("""
                        INSERT INTO ws_dashboard_widget (id, dashboard_id, tenant, title, widget_type, position, col_span, query_id, sql_text, cid, engine, catalog, schema_name, config_json, markdown_text, updated_at)
                        VALUES (:id, :d, :t, :title, :type, :pos, :span, :qid, :sql, :cid, :eng, :cat, :sch, :cfg, :md, :now)
                        """)
                .bind("id", widgetId).bind("d", dashId).bind("t", tenant)
                .bind("title", nonBlank(w.path("title").asText(""), "图表组件"))
                .bind("type", nonBlank(w.path("widgetType").asText(""), "BAR").toUpperCase())
                .bind("pos", pos).bind("span", clamp(w.path("colSpan").asInt(6), 3, 12))
                .bind("qid", blankToNull(w.path("queryId").asText("")))
                .bind("sql", w.path("queryId").asText("").isBlank() ? w.path("sql").asText("") : "")
                .bind("cid", blankToNull(w.path("cid").asText("")))
                .bind("eng", nonBlank(w.path("engine").asText(""), "TRINO").toUpperCase())
                .bind("cat", w.path("catalog").asText(""))
                .bind("sch", w.path("schema").asText(""))
                .bind("cfg", toJsonObject(w.get("config")))
                .bind("md", w.path("markdown").asText(""))
                .bind("now", ts(now)).execute();
    }

    /* ==================== SQL Alerts ==================== */

    public List<Map<String, Object>> listAlerts(AuthenticatedUser user)
    {
        return acl.visible(user, "alert", listAlerts(user.tenant())).stream().map(row -> publicDefinition("alert", row)).toList();
    }

    private List<Map<String, Object>> listAlerts(String tenant)
    {
        return jdbi.withHandle(h -> h.createQuery("SELECT * FROM ws_alert WHERE tenant = :t ORDER BY updated_at DESC")
                .bind("t", tenant).mapToMap().list().stream().map(AnalyticsStore::alertRow).toList());
    }

    public Map<String, Object> getAlert(String tenant, String id)
    {
        return jdbi.withHandle(h -> h.createQuery("SELECT * FROM ws_alert WHERE id = :id AND tenant = :t")
                .bind("id", id).bind("t", tenant).mapToMap().findOne().map(AnalyticsStore::alertRow)
                .orElseThrow(() -> WorkspaceApiException.notFound("告警规则不存在或不属于当前租户")));
    }

    public List<Map<String, Object>> listAlertEvents(AuthenticatedUser user, String alertId, int limit)
    {
        List<String> visible;
        if (alertId != null) {
            requireVisible(user, "alert", getAlert(user.tenant(), alertId));
            visible = List.of(alertId);
        }
        else {
            visible = listAlerts(user).stream().map(alert -> str(alert.get("id"))).toList();
        }
        if (visible.isEmpty()) {
            return List.of();
        }
        // Filter by the current asset grant before applying the global event limit.
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT id, alert_id, triggered_by, duration_ms, created_at
                        FROM ws_alert_event
                        WHERE tenant = :t AND alert_id IN (<alerts>)
                        ORDER BY created_at DESC, id DESC LIMIT :lim
                        """)
                .bind("t", user.tenant()).bindList("alerts", visible).bind("lim", clamp(limit, 1, 200))
                .mapToMap().list().stream().map(AnalyticsStore::alertEventRow).toList());
    }

    public Map<String, Object> createAlert(String tenant, String owner, JsonNode body)
    {
        String name = requireName(body.path("name").asText(""), "告警名称");
        String sql = body.path("sql").asText("").trim();
        if (sql.isEmpty() && body.path("queryId").asText("").isBlank()) throw WorkspaceApiException.badRequest("EMPTY_SQL", "告警绑定 SQL 不能为空");
        String cid = body.path("cid").asText("").trim();
        if (cid.isEmpty()) throw WorkspaceApiException.badRequest("EMPTY_CID", "请选择告警执行数据源");
        String id = newId("alrt");
        Instant now = Instant.now();
        jdbi.useHandle(h -> h.createUpdate("""
                        INSERT INTO ws_alert (id, tenant, name, description, owner, query_id, sql_text, cid, engine, catalog, schema_name,
                                              value_column, operator, threshold, severity, schedule_cron, webhook_url, enabled, favorite, state, created_at, updated_at)
                        VALUES (:id, :t, :name, :desc, :owner, :qid, :sql, :cid, :eng, :cat, :sch, :col, :op, :thr, :sev, :cron, :wh, :en, :fav, 'UNKNOWN', :now, :now)
                        """)
                .bind("id", id).bind("t", tenant).bind("name", name)
                .bind("desc", body.path("description").asText("")).bind("owner", owner)
                .bind("qid", blankToNull(body.path("queryId").asText("")))
                .bind("sql", body.path("queryId").asText("").isBlank() ? sql : "").bind("cid", cid)
                .bind("eng", nonBlank(body.path("engine").asText(""), "TRINO").toUpperCase())
                .bind("cat", body.path("catalog").asText("")).bind("sch", body.path("schema").asText(""))
                .bind("col", body.path("valueColumn").asText(""))
                .bind("op", nonBlank(body.path("operator").asText(""), "GT").toUpperCase())
                .bind("thr", body.path("threshold").asDouble(0))
                .bind("sev", nonBlank(body.path("severity").asText(""), "WARNING").toUpperCase())
                .bind("cron", nonBlank(body.path("scheduleCron").asText(""), "0 */1 * * *"))
                .bind("wh", body.path("webhookUrl").asText(""))
                .bind("en", body.path("enabled").asBoolean(true))
                .bind("fav", body.path("favorite").asBoolean(false))
                .bind("now", ts(now)).execute());
        return getAlert(tenant, id);
    }

    public Map<String, Object> updateAlert(String tenant, String id, JsonNode body)
    {
        Instant now = Instant.now();
        jdbi.useHandle(h -> {
            requireExists(h, "ws_alert", id, tenant, "告警规则不存在或不属于当前租户");
            h.createUpdate("""
                            UPDATE ws_alert SET
                              name = COALESCE(:name, name), description = COALESCE(:desc, description),
                              sql_text = CASE WHEN query_id IS NOT NULL THEN '' ELSE COALESCE(:sql, sql_text) END, cid = COALESCE(:cid, cid),
                              engine = COALESCE(:eng, engine), catalog = COALESCE(:cat, catalog), schema_name = COALESCE(:sch, schema_name),
                              value_column = COALESCE(:col, value_column), operator = COALESCE(:op, operator),
                              threshold = COALESCE(:thr, threshold), severity = COALESCE(:sev, severity),
                              schedule_cron = COALESCE(:cron, schedule_cron), webhook_url = COALESCE(:wh, webhook_url),
                              enabled = COALESCE(:en, enabled), favorite = COALESCE(:fav, favorite), updated_at = :now
                            WHERE id = :id AND tenant = :t
                            """)
                    .bind("name", body.has("name") ? requireName(body.path("name").asText(""), "告警名称") : null)
                    .bind("desc", body.has("description") ? body.path("description").asText("") : null)
                    .bind("sql", body.has("sql") ? body.path("sql").asText("") : null)
                    .bind("cid", body.has("cid") ? body.path("cid").asText("") : null)
                    .bind("eng", body.has("engine") ? body.path("engine").asText("TRINO").toUpperCase() : null)
                    .bind("cat", body.has("catalog") ? body.path("catalog").asText("") : null)
                    .bind("sch", body.has("schema") ? body.path("schema").asText("") : null)
                    .bind("col", body.has("valueColumn") ? body.path("valueColumn").asText("") : null)
                    .bind("op", body.has("operator") ? body.path("operator").asText("GT").toUpperCase() : null)
                    .bind("thr", body.has("threshold") ? body.path("threshold").asDouble() : null)
                    .bind("sev", body.has("severity") ? body.path("severity").asText("WARNING").toUpperCase() : null)
                    .bind("cron", body.has("scheduleCron") ? body.path("scheduleCron").asText("") : null)
                    .bind("wh", body.has("webhookUrl") ? body.path("webhookUrl").asText("") : null)
                    .bind("en", body.has("enabled") ? body.path("enabled").asBoolean() : null)
                    .bind("fav", body.has("favorite") ? body.path("favorite").asBoolean() : null)
                    .bind("now", ts(now)).bind("id", id).bind("t", tenant).execute();
        });
        return getAlert(tenant, id);
    }

    Map<String, Object> recordAlertEvaluation(String tenant, Map<String, Object> alert, String account, String state,
            String observedValue, String thresholdText, String message, String webhookStatus, long durationMs)
    {
        Instant now = Instant.now();
        // The event records that a check ran. Only the current response contains its outcome.
        jdbi.useHandle(h -> h.createUpdate("""
                        INSERT INTO ws_alert_event (alert_id, tenant, triggered_by, state, duration_ms, created_at)
                        VALUES (:aid, :t, :acc, 'CHECKED', :dur, :now)
                        """)
                .bind("aid", str(alert.get("id"))).bind("t", tenant).bind("acc", account)
                .bind("dur", durationMs).bind("now", ts(now)).execute());
        Map<String, Object> checked = new LinkedHashMap<>(alert);
        checked.put("state", state);
        checked.put("lastValue", observedValue);
        checked.put("lastCheckedAt", now);
        if ("TRIGGERED".equals(state)) {
            checked.put("lastTriggeredAt", now);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("alert", checked);
        out.put("state", state);
        out.put("observedValue", observedValue);
        out.put("thresholdText", thresholdText);
        out.put("message", message);
        out.put("webhookStatus", webhookStatus);
        out.put("durationMs", durationMs);
        out.put("checkedAt", now);
        return out;
    }

    public void deleteAlert(String tenant, String id)
    {
        deleteById(jdbi, "ws_alert", tenant, id, "告警规则不存在或不属于当前租户");
    }

    /* ==================== Genie Spaces ==================== */

    public List<Map<String, Object>> listGenieSpaces(AuthenticatedUser user)
    {
        return acl.visible(user, "genie", listGenieSpaces(user.tenant()));
    }

    private List<Map<String, Object>> listGenieSpaces(String tenant)
    {
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT s.*
                        FROM ws_genie_space s WHERE s.tenant = :t ORDER BY s.updated_at DESC
                        """)
                .bind("t", tenant).mapToMap().list().stream().map(AnalyticsStore::genieSpaceRow).toList());
    }

    public Map<String, Object> getGenieSpace(String tenant, String id)
    {
        return jdbi.withHandle(h -> {
            Map<String, Object> sp = h.createQuery("SELECT * FROM ws_genie_space WHERE id = :id AND tenant = :t")
                    .bind("id", id).bind("t", tenant).mapToMap().findOne().map(AnalyticsStore::genieSpaceRow)
                    .orElseThrow(() -> WorkspaceApiException.notFound("智能问数空间不存在或不属于当前租户"));
            sp.put("messages", List.of());
            return sp;
        });
    }

    public Map<String, Object> createGenieSpace(String tenant, String owner, JsonNode body)
    {
        String name = requireName(body.path("name").asText(""), "问数空间名称");
        String id = newId("gn");
        Instant now = Instant.now();
        jdbi.useHandle(h -> h.createUpdate("""
                        INSERT INTO ws_genie_space (id, tenant, name, description, owner, domain, certified, deprecated, favorite, tags_json,
                                                    cid, engine, catalog, schema_name, tables_json, instructions, sample_questions_json, ai_endpoint_id, created_at, updated_at)
                        VALUES (:id, :t, :name, :desc, :owner, :dom, :cert, :dep, :fav, :tags, :cid, :eng, :cat, :sch, :tbls, :inst, :qs, :ep, :now, :now)
                        """)
                .bind("id", id).bind("t", tenant).bind("name", name)
                .bind("desc", body.path("description").asText("")).bind("owner", owner)
                .bind("dom", body.path("domain").asText(""))
                .bind("cert", body.path("certified").asBoolean(false))
                .bind("dep", body.path("deprecated").asBoolean(false))
                .bind("fav", body.path("favorite").asBoolean(false))
                .bind("tags", toJsonArray(body.get("tags")))
                .bind("cid", body.path("cid").asText(""))
                .bind("eng", nonBlank(body.path("engine").asText(""), "TRINO").toUpperCase())
                .bind("cat", body.path("catalog").asText(""))
                .bind("sch", body.path("schema").asText(""))
                .bind("tbls", toJsonArray(body.get("tables")))
                .bind("inst", body.path("instructions").asText(""))
                .bind("qs", toJsonArray(body.get("sampleQuestions")))
                .bind("ep", blankToNull(body.path("aiEndpointId").asText("")))
                .bind("now", ts(now)).execute());
        return getGenieSpace(tenant, id);
    }

    public Map<String, Object> updateGenieSpace(String tenant, String id, JsonNode body)
    {
        Instant now = Instant.now();
        jdbi.useHandle(h -> {
            requireExists(h, "ws_genie_space", id, tenant, "智能问数空间不存在或不属于当前租户");
            h.createUpdate("""
                            UPDATE ws_genie_space SET
                              name = COALESCE(:name, name), description = COALESCE(:desc, description),
                              domain = COALESCE(:dom, domain), certified = COALESCE(:cert, certified),
                              deprecated = COALESCE(:dep, deprecated), favorite = COALESCE(:fav, favorite),
                              tags_json = COALESCE(:tags, tags_json), cid = COALESCE(:cid, cid),
                              engine = COALESCE(:eng, engine), catalog = COALESCE(:cat, catalog), schema_name = COALESCE(:sch, schema_name),
                              tables_json = COALESCE(:tbls, tables_json), instructions = COALESCE(:inst, instructions),
                              sample_questions_json = COALESCE(:qs, sample_questions_json), ai_endpoint_id = COALESCE(:ep, ai_endpoint_id),
                              updated_at = :now
                            WHERE id = :id AND tenant = :t
                            """)
                    .bind("name", body.has("name") ? requireName(body.path("name").asText(""), "问数空间名称") : null)
                    .bind("desc", body.has("description") ? body.path("description").asText("") : null)
                    .bind("dom", body.has("domain") ? body.path("domain").asText("") : null)
                    .bind("cert", body.has("certified") ? body.path("certified").asBoolean() : null)
                    .bind("dep", body.has("deprecated") ? body.path("deprecated").asBoolean() : null)
                    .bind("fav", body.has("favorite") ? body.path("favorite").asBoolean() : null)
                    .bind("tags", body.has("tags") ? toJsonArray(body.get("tags")) : null)
                    .bind("cid", body.has("cid") ? body.path("cid").asText("") : null)
                    .bind("eng", body.has("engine") ? body.path("engine").asText("TRINO").toUpperCase() : null)
                    .bind("cat", body.has("catalog") ? body.path("catalog").asText("") : null)
                    .bind("sch", body.has("schema") ? body.path("schema").asText("") : null)
                    .bind("tbls", body.has("tables") ? toJsonArray(body.get("tables")) : null)
                    .bind("inst", body.has("instructions") ? body.path("instructions").asText("") : null)
                    .bind("qs", body.has("sampleQuestions") ? toJsonArray(body.get("sampleQuestions")) : null)
                    .bind("ep", body.has("aiEndpointId") ? body.path("aiEndpointId").asText("") : null)
                    .bind("now", ts(now)).bind("id", id).bind("t", tenant).execute();
        });
        return getGenieSpace(tenant, id);
    }

    public void deleteGenieSpace(String tenant, String id)
    {
        deleteById(jdbi, "ws_genie_space", tenant, id, "智能问数空间不存在或不属于当前租户");
    }

    /* ==================== Row Mappers ==================== */

    private static Map<String, Object> notebookRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id")); m.put("tenantId", r.get("tenant")); m.put("folderId", r.get("folder_id"));
        m.put("name", r.get("name")); m.put("description", r.get("description"));
        m.put("defaultCid", r.get("default_cid")); m.put("defaultEngine", r.get("default_engine"));
        m.put("defaultCatalog", r.get("default_catalog")); m.put("defaultSchema", r.get("default_schema"));
        m.put("owner", r.get("owner")); m.put("tags", parseJsonOr(r.get("tags_json"), List.of()));
        if (r.containsKey("cell_count")) m.put("cellCount", num(r.get("cell_count")));
        m.put("createdAt", toInstant(r.get("created_at"))); m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }

    private static Map<String, Object> cellRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id")); m.put("notebookId", r.get("notebook_id")); m.put("position", r.get("position"));
        m.put("cellType", r.get("cell_type")); m.put("title", r.get("title")); m.put("content", r.get("content"));
        m.put("cid", r.get("cid")); m.put("engine", r.get("engine")); m.put("catalog", r.get("catalog"));
        m.put("schema", r.get("schema_name")); m.put("readOnly", Boolean.TRUE.equals(r.get("read_only")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }

    private static Map<String, Object> dashboardRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id")); m.put("tenantId", r.get("tenant")); m.put("name", r.get("name"));
        m.put("description", r.get("description")); m.put("owner", r.get("owner")); m.put("domain", r.get("domain"));
        m.put("certified", Boolean.TRUE.equals(r.get("certified"))); m.put("deprecated", Boolean.TRUE.equals(r.get("deprecated")));
        m.put("favorite", Boolean.TRUE.equals(r.get("favorite"))); m.put("published", Boolean.TRUE.equals(r.get("published")));
        m.put("refreshCron", r.get("refresh_cron")); m.put("tags", parseJsonOr(r.get("tags_json"), List.of()));
        if (r.containsKey("widget_count")) m.put("widgetCount", num(r.get("widget_count")));
        m.put("createdAt", toInstant(r.get("created_at"))); m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }

    private static Map<String, Object> widgetRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id")); m.put("dashboardId", r.get("dashboard_id")); m.put("title", r.get("title"));
        m.put("widgetType", r.get("widget_type")); m.put("position", r.get("position")); m.put("colSpan", r.get("col_span"));
        m.put("queryId", r.get("query_id")); m.put("sql", r.get("query_id") == null ? r.get("sql_text") : ""); m.put("cid", r.get("cid"));
        m.put("engine", r.get("engine")); m.put("catalog", r.get("catalog")); m.put("schema", r.get("schema_name"));
        m.put("config", parseJsonOr(r.get("config_json"), Map.of())); m.put("markdown", r.get("markdown_text"));
        return m;
    }

    private static Map<String, Object> alertRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id")); m.put("tenantId", r.get("tenant")); m.put("name", r.get("name"));
        m.put("description", r.get("description")); m.put("owner", r.get("owner")); m.put("queryId", r.get("query_id"));
        m.put("sql", r.get("query_id") == null ? r.get("sql_text") : ""); m.put("cid", r.get("cid")); m.put("engine", r.get("engine"));
        m.put("catalog", r.get("catalog")); m.put("schema", r.get("schema_name")); m.put("valueColumn", r.get("value_column"));
        m.put("operator", r.get("operator")); m.put("threshold", r.get("threshold")); m.put("severity", r.get("severity"));
        m.put("scheduleCron", r.get("schedule_cron")); m.put("webhookUrl", r.get("webhook_url"));
        m.put("enabled", Boolean.TRUE.equals(r.get("enabled"))); m.put("favorite", Boolean.TRUE.equals(r.get("favorite")));
        m.put("state", "UNKNOWN");
        m.put("createdAt", toInstant(r.get("created_at"))); m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }

    private static Map<String, Object> alertEventRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id")); m.put("alertId", r.get("alert_id")); m.put("triggeredBy", r.get("triggered_by"));
        m.put("state", "CHECKED");
        m.put("durationMs", r.get("duration_ms"));
        m.put("createdAt", toInstant(r.get("created_at")));
        return m;
    }

    private static Map<String, Object> genieSpaceRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id")); m.put("tenantId", r.get("tenant")); m.put("name", r.get("name"));
        m.put("description", r.get("description")); m.put("owner", r.get("owner")); m.put("domain", r.get("domain"));
        m.put("certified", Boolean.TRUE.equals(r.get("certified"))); m.put("deprecated", Boolean.TRUE.equals(r.get("deprecated")));
        m.put("favorite", Boolean.TRUE.equals(r.get("favorite"))); m.put("tags", parseJsonOr(r.get("tags_json"), List.of()));
        m.put("cid", r.get("cid")); m.put("engine", r.get("engine")); m.put("catalog", r.get("catalog"));
        m.put("schema", r.get("schema_name")); m.put("tables", parseJsonOr(r.get("tables_json"), List.of()));
        m.put("instructions", r.get("instructions")); m.put("sampleQuestions", parseJsonOr(r.get("sample_questions_json"), List.of()));
        m.put("aiEndpointId", r.get("ai_endpoint_id"));
        m.put("createdAt", toInstant(r.get("created_at"))); m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }
}
