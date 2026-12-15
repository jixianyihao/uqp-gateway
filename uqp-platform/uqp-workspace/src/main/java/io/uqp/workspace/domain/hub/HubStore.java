package io.uqp.workspace.domain.hub;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import org.jdbi.v3.core.Jdbi;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.uqp.workspace.support.StoreSupport.*;

/**
 * Tenant-isolated repository for Platform Hub metadata: Business Domains and Enterprise Marketplace Listings/Installs.
 */
public final class HubStore
{
    private final Jdbi jdbi;

    public HubStore(Jdbi jdbi)
    {
        this.jdbi = jdbi;
    }

    /* ==================== Domains ==================== */

    public List<Map<String, Object>> listDomains(String tenant)
    {
        return jdbi.withHandle(h -> h.createQuery(
                        "SELECT id, tenant, name, description, owner, created_at FROM ws_domain WHERE tenant = :t ORDER BY name ASC")
                .bind("t", tenant).mapToMap().list().stream().map(HubStore::domainRow).toList());
    }

    public Map<String, Object> createDomain(String tenant, String owner, String name, String description)
    {
        String clean = requireName(name, "领域名称");
        String id = newId("dom");
        Instant now = Instant.now();
        jdbi.useHandle(h -> h.createUpdate(
                        "INSERT INTO ws_domain (id, tenant, name, description, owner, created_at) VALUES (:id, :t, :n, :d, :o, :now) ON CONFLICT (tenant, name) DO NOTHING")
                .bind("id", id).bind("t", tenant).bind("n", clean).bind("d", nonNull(description)).bind("o", owner).bind("now", ts(now)).execute());
        return jdbi.withHandle(h -> h.createQuery(
                        "SELECT id, tenant, name, description, owner, created_at FROM ws_domain WHERE tenant = :t AND name = :n")
                .bind("t", tenant).bind("n", clean).mapToMap().findFirst().map(HubStore::domainRow).orElseThrow());
    }

    /* ==================== Marketplace ==================== */

    public List<Map<String, Object>> listMarketplaceListings(String tenant)
    {
        return jdbi.withHandle(h -> h.createQuery(
                        "SELECT * FROM ws_marketplace_listing WHERE tenant = '*' OR tenant = :t ORDER BY install_count DESC, created_at DESC")
                .bind("t", tenant).mapToMap().list().stream().map(HubStore::marketplaceRow)
                .filter(HubStore::supportedListing).toList());
    }

    // Leave older templates in storage so their installation history and cloned assets remain intact.
    private static boolean supportedListing(Map<String, Object> listing)
    {
        try {
            MarketplaceTarget.validate(str(listing.get("engine")), (JsonNode) listing.get("payload"));
            return true;
        }
        catch (WorkspaceApiException unsupported) {
            return false;
        }
    }

    public Map<String, Object> getMarketplaceListing(String tenant, String id)
    {
        return jdbi.withHandle(h -> h.createQuery(
                        "SELECT * FROM ws_marketplace_listing WHERE id = :id AND (tenant = '*' OR tenant = :t)")
                .bind("id", id).bind("t", tenant).mapToMap().findOne().map(HubStore::marketplaceRow)
                .orElseThrow(() -> WorkspaceApiException.notFound("集市商品不存在或当前租户无权查看")));
    }

    public Map<String, Object> publishMarketplaceListing(String tenant, String owner, JsonNode body)
    {
        String title = requireName(body.path("title").asText(""), "商品标题");
        String engine = MarketplaceTarget.validate(MarketplaceTarget.field(body, "engine"), body.path("payload"));
        String id = newId("mkt");
        Instant now = Instant.now();
        jdbi.useHandle(h -> h.createUpdate("""
                        INSERT INTO ws_marketplace_listing (id, tenant, title, summary, category, provider, asset_kind, engine, payload_json, tags_json, created_at, updated_at)
                        VALUES (:id, :t, :title, :sum, :cat, :prov, :kind, :eng, :pay, :tags, :now, :now)
                        """)
                .bind("id", id).bind("t", tenant).bind("title", title)
                .bind("sum", body.path("summary").asText(""))
                .bind("cat", nonBlank(body.path("category").asText(""), "数据产品"))
                .bind("prov", nonBlank(body.path("provider").asText(""), owner))
                .bind("kind", nonBlank(body.path("assetKind").asText(""), "QUERY_PACK").toUpperCase())
                .bind("eng", engine)
                .bind("pay", toJsonObject(body.get("payload")))
                .bind("tags", toJsonArray(body.get("tags"))).bind("now", ts(now)).execute());
        return getMarketplaceListing(tenant, id);
    }

    public void recordMarketplaceInstall(String tenant, String account, String listingId, String installedAssetId, String installedAssetKind)
    {
        Instant now = Instant.now();
        jdbi.useHandle(h -> {
            h.createUpdate("UPDATE ws_marketplace_listing SET install_count = install_count + 1, updated_at = :now WHERE id = :id")
                    .bind("now", ts(now)).bind("id", listingId).execute();
            h.createUpdate("""
                            INSERT INTO ws_marketplace_install (id, listing_id, tenant, account, installed_asset_id, installed_asset_kind, installed_at)
                            VALUES (:id, :lid, :t, :acc, :aid, :ak, :now)
                            """)
                    .bind("id", newId("inst")).bind("lid", listingId).bind("t", tenant).bind("acc", account)
                    .bind("aid", installedAssetId).bind("ak", installedAssetKind).bind("now", ts(now)).execute();
        });
    }

    public List<Map<String, Object>> listMarketplaceInstalls(String tenant)
    {
        return jdbi.withHandle(h -> h.createQuery("""
                        SELECT i.*, l.title AS listing_title, l.category, l.provider
                        FROM ws_marketplace_install i
                        JOIN ws_marketplace_listing l ON l.id = i.listing_id
                        WHERE i.tenant = :t ORDER BY i.installed_at DESC LIMIT 100
                        """)
                .bind("t", tenant).mapToMap().list().stream().map(r -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", r.get("id"));
                    m.put("listingId", r.get("listing_id"));
                    m.put("listingTitle", r.get("listing_title"));
                    m.put("category", r.get("category"));
                    m.put("provider", r.get("provider"));
                    m.put("account", r.get("account"));
                    m.put("installedAssetId", r.get("installed_asset_id"));
                    m.put("installedAssetKind", r.get("installed_asset_kind"));
                    m.put("installedAt", toInstant(r.get("installed_at")));
                    return m;
                }).toList());
    }

    /* ==================== Row Mappers ==================== */

    private static Map<String, Object> domainRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("tenantId", r.get("tenant"));
        m.put("name", r.get("name"));
        m.put("description", r.get("description"));
        m.put("owner", r.get("owner"));
        m.put("createdAt", toInstant(r.get("created_at")));
        return m;
    }

    private static Map<String, Object> marketplaceRow(Map<String, Object> r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.get("id"));
        m.put("tenantId", r.get("tenant"));
        m.put("builtIn", "*".equals(r.get("tenant")));
        m.put("title", r.get("title"));
        m.put("summary", r.get("summary"));
        m.put("category", r.get("category"));
        m.put("provider", r.get("provider"));
        m.put("assetKind", r.get("asset_kind"));
        m.put("engine", r.get("engine"));
        m.put("payload", parseJsonOr(r.get("payload_json"), WorkspaceJson.MAPPER.createObjectNode()));
        m.put("installCount", r.get("install_count"));
        m.put("tags", parseJsonOr(r.get("tags_json"), List.of()));
        m.put("createdAt", toInstant(r.get("created_at")));
        m.put("updatedAt", toInstant(r.get("updated_at")));
        return m;
    }
}
