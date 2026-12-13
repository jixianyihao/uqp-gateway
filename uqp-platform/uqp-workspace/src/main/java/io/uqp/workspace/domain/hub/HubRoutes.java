package io.uqp.workspace.domain.hub;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;

import java.util.Map;

import static io.uqp.workspace.support.RouteSupport.*;

/**
 * REST routes for Business Domains, Discover, Marketplace, and Compute Overview.
 */
public final class HubRoutes
{
    private final WorkspaceAuth auth;
    private final HubStore store;
    private final HubService service;

    public HubRoutes(WorkspaceAuth auth, HubStore store, HubService service)
    {
        this.auth = auth;
        this.store = store;
        this.service = service;
    }

    public void register(JavalinDefaultRoutingApi app)
    {
        app.get("/ws/api/v1/domains", this::listDomains);
        app.post("/ws/api/v1/domains", this::createDomain);
        app.get("/ws/api/v1/discover", this::discover);
        app.get("/ws/api/v1/compute/overview", this::computeOverview);

        app.get("/ws/api/v1/marketplace/listings", this::listMarketplaceListings);
        app.post("/ws/api/v1/marketplace/listings", this::publishMarketplaceListing);
        app.post("/ws/api/v1/marketplace/listings/{id}/install", this::installMarketplaceListing);
        app.get("/ws/api/v1/marketplace/installs", this::listMarketplaceInstalls);
    }

    private void listDomains(Context ctx) { ctx.json(Map.of("domains", store.listDomains(requireUser(auth, ctx).tenant()))); }
    private void createDomain(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        JsonNode body = parseBody(ctx);
        ctx.status(201).json(store.createDomain(u.tenant(), u.account(), body.path("name").asText(""), body.path("description").asText("")));
    }
    private void discover(Context ctx) { ctx.json(service.buildDiscoverFeed(requireUser(auth, ctx), clientIp(ctx))); }
    private void computeOverview(Context ctx) { ctx.json(service.buildComputeOverview(requireUser(auth, ctx), clientIp(ctx))); }

    private void listMarketplaceListings(Context ctx) { ctx.json(Map.of("listings", store.listMarketplaceListings(requireUser(auth, ctx).tenant()))); }
    private void publishMarketplaceListing(Context ctx) { AuthenticatedUser u = requireUser(auth, ctx); ctx.status(201).json(store.publishMarketplaceListing(u.tenant(), u.account(), parseBody(ctx))); }
    private void installMarketplaceListing(Context ctx) { ctx.status(201).json(service.installMarketplaceListing(requireUser(auth, ctx), clientIp(ctx), ctx.pathParam("id"))); }
    private void listMarketplaceInstalls(Context ctx) { ctx.json(Map.of("installs", store.listMarketplaceInstalls(requireUser(auth, ctx).tenant()))); }
}
