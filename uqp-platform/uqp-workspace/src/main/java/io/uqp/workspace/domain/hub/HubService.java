package io.uqp.workspace.domain.hub;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.workspace.ConsoleInternalClient;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.ai.AiStore;
import io.uqp.workspace.domain.analytics.AnalyticsStore;
import io.uqp.workspace.domain.engineering.EngineeringStore;
import io.uqp.workspace.domain.ml.MlStore;
import io.uqp.workspace.gateway.TrinoStatementBridge;
import io.uqp.workspace.store.WorkspaceStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static io.uqp.workspace.support.StoreSupport.nonBlank;
import static io.uqp.workspace.support.StoreSupport.str;

/**
 * Cross-domain read/install orchestrator for Marketplace one-click installation, Discover feed aggregation,
 * and Compute Overview aggregation.
 */
public final class HubService
{
    private static final Logger log = LoggerFactory.getLogger(HubService.class);

    private final HubStore hubStore;
    private final WorkspaceStore workspaceStore;
    private final AnalyticsStore analyticsStore;
    private final EngineeringStore engineeringStore;
    private final AiStore aiStore;
    private final MlStore mlStore;
    private final WorkspaceAuth auth;
    private final TrinoStatementBridge bridge;
    private final ConsoleInternalClient consoleClient;

    public HubService(
            HubStore hubStore,
            WorkspaceStore workspaceStore,
            AnalyticsStore analyticsStore,
            EngineeringStore engineeringStore,
            AiStore aiStore,
            MlStore mlStore,
            WorkspaceAuth auth,
            TrinoStatementBridge bridge,
            ConsoleInternalClient consoleClient)
    {
        this.hubStore = hubStore;
        this.workspaceStore = workspaceStore;
        this.analyticsStore = analyticsStore;
        this.engineeringStore = engineeringStore;
        this.aiStore = aiStore;
        this.mlStore = mlStore;
        this.auth = auth;
        this.bridge = bridge;
        this.consoleClient = consoleClient;
    }

    public Map<String, Object> installMarketplaceListing(AuthenticatedUser user, String clientIp, String listingId)
    {
        Map<String, Object> listing = hubStore.getMarketplaceListing(user.tenant(), listingId);
        String kind = str(listing.get("assetKind")).toUpperCase(Locale.ROOT);
        String wantedEngine = nonBlank(str(listing.get("engine")), "TRINO").toUpperCase(Locale.ROOT);
        JsonNode payload = WorkspaceJson.MAPPER.valueToTree(listing.get("payload"));

        String cid = "";
        String engine = wantedEngine;
        String catalog = "";
        try {
            String ssoToken = auth.requireUserSsoToken(user);
            List<Map<String, Object>> catalogs = bridge.listCatalogs(
                    user.tenant(), user.account(), ssoToken, clientIp, user.identity().dedicatedEndpoint());
            Map<String, Object> matched = catalogs.stream()
                    .filter(c -> wantedEngine.equalsIgnoreCase(str(c.get("engine"))))
                    .findFirst()
                    .orElse(catalogs.isEmpty() ? null : catalogs.getFirst());
            if (matched != null) {
                cid = str(matched.get("cid"));
                engine = nonBlank(str(matched.get("engine")), wantedEngine);
                catalog = str(matched.get("catalog"));
            }
        }
        catch (RuntimeException e) {
            log.debug("Marketplace install auto-catalog lookup skipped: {}", e.getMessage());
        }

        String installedId;
        Object installedAsset;
        switch (kind) {
            case "DASHBOARD_TEMPLATE" -> {
                ObjectNode dashBody = WorkspaceJson.MAPPER.createObjectNode();
                dashBody.put("name", nonBlank(payload.path("dashboardName").asText(""), str(listing.get("title"))));
                dashBody.put("description", str(listing.get("summary")));
                dashBody.put("domain", str(listing.get("category")));
                dashBody.put("certified", true);
                dashBody.put("published", true);
                ArrayNode widgetsOut = dashBody.putArray("widgets");
                JsonNode rawWidgets = payload.get("widgets");
                if (rawWidgets != null && rawWidgets.isArray()) {
                    for (JsonNode w : rawWidgets) {
                        ObjectNode wc = w.deepCopy();
                        if (wc.path("cid").asText("").isEmpty()) wc.put("cid", cid);
                        if (wc.path("engine").asText("").isEmpty()) wc.put("engine", engine);
                        if (wc.path("catalog").asText("").isEmpty()) wc.put("catalog", catalog);
                        widgetsOut.add(wc);
                    }
                }
                Map<String, Object> created = analyticsStore.createDashboard(user.tenant(), user.account(), dashBody);
                installedId = str(created.get("id"));
                installedAsset = created;
            }
            case "NOTEBOOK_TEMPLATE" -> {
                ObjectNode nbBody = WorkspaceJson.MAPPER.createObjectNode();
                nbBody.put("name", nonBlank(payload.path("notebookName").asText(""), str(listing.get("title"))));
                nbBody.put("description", str(listing.get("summary")));
                nbBody.put("defaultCid", cid);
                nbBody.put("defaultEngine", engine);
                nbBody.put("defaultCatalog", catalog);
                nbBody.put("defaultSchema", payload.path("defaultSchema").asText("tiny"));
                ArrayNode cellsOut = nbBody.putArray("cells");
                JsonNode rawCells = payload.get("cells");
                if (rawCells != null && rawCells.isArray()) {
                    for (JsonNode c : rawCells) {
                        ObjectNode cc = c.deepCopy();
                        if (cc.path("cid").asText("").isEmpty()) cc.put("cid", cid);
                        if (cc.path("engine").asText("").isEmpty()) cc.put("engine", engine);
                        if (cc.path("catalog").asText("").isEmpty()) cc.put("catalog", catalog);
                        cellsOut.add(cc);
                    }
                }
                Map<String, Object> created = analyticsStore.createNotebook(user.tenant(), user.account(), nbBody);
                installedId = str(created.get("id"));
                installedAsset = created;
            }
            default -> {
                String sql = payload.path("sql").asText("SELECT 1 AS installed");
                String qName = nonBlank(payload.path("queryName").asText(""), str(listing.get("title")));
                String sch = payload.path("schema").asText("");
                Map<String, Object> created = workspaceStore.createQuery(
                        user.tenant(), user.account(), qName, str(listing.get("summary")), sql,
                        null, cid, catalog, sch, engine, List.of("集市安装", str(listing.get("category"))));
                installedId = str(created.get("id"));
                installedAsset = created;
            }
        }

        hubStore.recordMarketplaceInstall(user.tenant(), user.account(), listingId, installedId, kind);
        workspaceStore.audit(user.tenant(), user.account(), "MARKETPLACE_INSTALL", "marketplace", listingId, clientIp,
                Map.of("installedAssetId", installedId, "assetKind", kind));
        return Map.of("listingId", listingId, "installedAssetId", installedId, "installedAssetKind", kind, "asset", installedAsset);
    }

    public Map<String, Object> buildDiscoverFeed(AuthenticatedUser user, String clientIp)
    {
        String t = user.tenant();
        boolean isAdmin = user.identity().platformAdmin() || user.identity().adminTenants().contains(t);
        List<Map<String, Object>> items = new ArrayList<>();

        for (Map<String, Object> q : workspaceStore.listQueries(t, user.account(), isAdmin)) {
            items.add(discoverItem("query", str(q.get("id")), str(q.get("name")), str(q.get("description")),
                    str(q.get("owner")), "", false, false, Boolean.TRUE.equals(q.get("favorite")),
                    q.get("tags"), str(q.get("engine")), q.get("updatedAt"), "sql-editor"));
        }
        for (Map<String, Object> nb : analyticsStore.listNotebooks(user)) {
            items.add(discoverItem("notebook", str(nb.get("id")), str(nb.get("name")), str(nb.get("description")),
                    str(nb.get("owner")), "", false, false, false, nb.get("tags"), str(nb.get("defaultEngine")), nb.get("updatedAt"), "notebooks"));
        }
        for (Map<String, Object> d : analyticsStore.listDashboards(user)) {
            items.add(discoverItem("dashboard", str(d.get("id")), str(d.get("name")), str(d.get("description")),
                    str(d.get("owner")), str(d.get("domain")), Boolean.TRUE.equals(d.get("certified")),
                    Boolean.TRUE.equals(d.get("deprecated")), Boolean.TRUE.equals(d.get("favorite")),
                    d.get("tags"), "BI", d.get("updatedAt"), "dashboards"));
        }
        for (Map<String, Object> pf : engineeringStore.listPrepFlows(user)) {
            items.add(discoverItem("prep", str(pf.get("id")), str(pf.get("name")), str(pf.get("description")),
                    str(pf.get("owner")), str(pf.get("domain")), Boolean.TRUE.equals(pf.get("certified")),
                    Boolean.TRUE.equals(pf.get("deprecated")), Boolean.TRUE.equals(pf.get("favorite")),
                    List.of(str(pf.get("sourceTable"))), str(pf.get("sourceEngine")), pf.get("updatedAt"), "visual-data-prep"));
        }
        for (Map<String, Object> g : analyticsStore.listGenieSpaces(user)) {
            items.add(discoverItem("genie", str(g.get("id")), str(g.get("name")), str(g.get("description")),
                    str(g.get("owner")), str(g.get("domain")), Boolean.TRUE.equals(g.get("certified")),
                    Boolean.TRUE.equals(g.get("deprecated")), Boolean.TRUE.equals(g.get("favorite")),
                    g.get("tags"), str(g.get("engine")), g.get("updatedAt"), "genie-agents"));
        }
        for (Map<String, Object> ft : mlStore.listFeatureTables(user)) {
            items.add(discoverItem("feature", str(ft.get("id")), str(ft.get("name")), str(ft.get("description")),
                    str(ft.get("owner")), "", false, false, false, ft.get("tags"), str(ft.get("engine")), ft.get("updatedAt"), "features"));
        }
        for (Map<String, Object> m : mlStore.listModels(user)) {
            items.add(discoverItem("model", str(m.get("id")), str(m.get("name")), str(m.get("description")),
                    str(m.get("owner")), str(m.get("domain")), Boolean.TRUE.equals(m.get("certified")),
                    Boolean.TRUE.equals(m.get("deprecated")), Boolean.TRUE.equals(m.get("favorite")),
                    m.get("tags"), str(m.get("framework")), m.get("updatedAt"), "models"));
        }

        List<Map<String, Object>> catalogs = List.of();
        try {
            catalogs = bridge.listCatalogs(t, user.account(), auth.requireUserSsoToken(user), clientIp, user.identity().dedicatedEndpoint());
        }
        catch (RuntimeException ignored) {
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("domains", hubStore.listDomains(t));
        out.put("items", items);
        out.put("catalogs", catalogs);
        return out;
    }

    public Map<String, Object> buildComputeOverview(AuthenticatedUser user, String clientIp)
    {
        String t = user.tenant();
        List<Map<String, Object>> catalogs = List.of();
        try {
            catalogs = bridge.listCatalogs(t, user.account(), auth.requireUserSsoToken(user), clientIp, user.identity().dedicatedEndpoint());
        }
        catch (RuntimeException ignored) {
        }
        JsonNode quota = null;
        try {
            quota = consoleClient.fetchQuota(t, user.account());
        }
        catch (Exception ignored) {
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("catalogs", catalogs);
        out.put("quota", quota);
        out.put("aiEndpoints", aiStore.listEndpoints(user));
        out.put("servingEndpoints", mlStore.listServingEndpoints(user));
        out.put("recentJobRuns", engineeringStore.listJobRuns(user, null, 20));
        out.put("dedicatedGateway", user.identity().dedicatedGateway());
        out.put("dedicatedEndpoint", user.identity().dedicatedEndpoint());
        out.put("defaultResourceGroup", user.identity().defaultResourceGroup());
        return out;
    }

    private static Map<String, Object> discoverItem(String kind, String id, String name, String desc, String owner,
            String domain, boolean certified, boolean deprecated, boolean favorite, Object tags, String badge, Object updatedAt, String route)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", kind); m.put("id", id); m.put("name", name); m.put("description", desc);
        m.put("owner", owner); m.put("domain", domain); m.put("certified", certified);
        m.put("deprecated", deprecated); m.put("favorite", favorite);
        m.put("tags", tags == null ? List.of() : tags); m.put("badge", badge);
        m.put("updatedAt", updatedAt); m.put("route", route);
        return m;
    }
}
