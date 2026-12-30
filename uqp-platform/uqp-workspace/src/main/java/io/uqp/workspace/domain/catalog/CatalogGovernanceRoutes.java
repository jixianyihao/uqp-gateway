package io.uqp.workspace.domain.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;

import java.util.LinkedHashMap;
import java.util.Map;

import static io.uqp.workspace.support.RouteSupport.*;

/**
 * REST routes powering Databricks-class Catalog Explorer tabs:
 * Annotations/Tags/Certification, Table Details/DDL, Permissions, History (Iceberg snapshots + Governance),
 * Lineage (auto SQL + external), Insights, Quality observations, and Column Profiling.
 */
public final class CatalogGovernanceRoutes
{
    private final WorkspaceAuth auth;
    private final CatalogGovernanceService service;

    public CatalogGovernanceRoutes(WorkspaceAuth auth, CatalogGovernanceService service)
    {
        this.auth = auth;
        this.service = service;
    }

    public void register(JavalinDefaultRoutingApi app)
    {
        app.get("/ws/api/v1/catalogs/annotations", this::listAnnotations);
        app.put("/ws/api/v1/catalogs/annotations", this::upsertAnnotation);

        app.get("/ws/api/v1/catalogs/{cid}/table-details", this::tableDetails);
        app.get("/ws/api/v1/catalogs/{cid}/table-permissions", this::tablePermissions);
        app.get("/ws/api/v1/catalogs/{cid}/table-history", this::tableHistory);
        app.get("/ws/api/v1/catalogs/{cid}/table-lineage", this::tableLineage);
        app.post("/ws/api/v1/catalogs/{cid}/external-lineage", this::addExternalLineage);
        app.delete("/ws/api/v1/catalogs/external-lineage/{id}", this::deleteExternalLineage);
        app.get("/ws/api/v1/catalogs/{cid}/table-insights", this::tableInsights);
        app.get("/ws/api/v1/catalogs/{cid}/table-quality", this::tableQuality);
        app.post("/ws/api/v1/catalogs/{cid}/column-profile", this::columnProfile);
    }

    private void listAnnotations(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(Map.of("annotations", service.listAnnotations(u, ctx.queryParam("cid"), ctx.queryParam("prefix"))));
    }

    private void upsertAnnotation(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        JsonNode body = parseBody(ctx);
        Map<String, String> tags = new LinkedHashMap<>();
        JsonNode tagsNode = body.path("tags");
        if (tagsNode.isObject()) {
            tagsNode.fields().forEachRemaining(e -> tags.put(e.getKey(), e.getValue().asText("")));
        }
        ctx.json(service.upsertAnnotation(
                u,
                clientIp(ctx),
                body.path("cid").asText(""),
                body.path("objectKind").asText("TABLE"),
                body.path("objectFqn").asText(""),
                body.path("comment").asText(""),
                tags,
                body.path("certification").asText("NONE")));
    }

    private void tableDetails(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(service.tableDetails(
                u, clientIp(ctx), ctx.pathParam("cid"),
                ctx.queryParam("engine"), ctx.queryParam("catalog"), ctx.queryParam("schema"), ctx.queryParam("table")));
    }

    private void tablePermissions(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(service.tablePermissions(
                u, clientIp(ctx), ctx.pathParam("cid"),
                ctx.queryParam("engine"), ctx.queryParam("catalog"), ctx.queryParam("schema"), ctx.queryParam("table")));
    }

    private void tableHistory(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(service.tableHistory(
                u, clientIp(ctx), ctx.pathParam("cid"),
                ctx.queryParam("engine"), ctx.queryParam("catalog"), ctx.queryParam("schema"), ctx.queryParam("table")));
    }

    private void tableLineage(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(service.tableLineage(
                u, clientIp(ctx), ctx.pathParam("cid"),
                ctx.queryParam("catalog"), ctx.queryParam("schema"), ctx.queryParam("table")));
    }

    private void addExternalLineage(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        JsonNode body = parseBody(ctx);
        String fqn = body.path("tableFqn").asText("");
        ctx.status(201).json(service.addExternalLineage(u, clientIp(ctx), ctx.pathParam("cid"), fqn, body));
    }

    private void deleteExternalLineage(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        service.deleteExternalLineage(u, clientIp(ctx), ctx.pathParam("id"));
        ctx.status(204);
    }

    private void tableInsights(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(service.tableInsights(
                u, clientIp(ctx), ctx.pathParam("cid"),
                ctx.queryParam("catalog"), ctx.queryParam("schema"), ctx.queryParam("table")));
    }

    private void tableQuality(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(service.tableQuality(
                u, clientIp(ctx), ctx.pathParam("cid"),
                ctx.queryParam("catalog"), ctx.queryParam("schema"), ctx.queryParam("table")));
    }

    private void columnProfile(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        JsonNode body = parseBody(ctx);
        ctx.json(service.columnProfile(
                u, clientIp(ctx), ctx.pathParam("cid"),
                body.path("engine").asText("TRINO"),
                body.path("catalog").asText(""),
                body.path("schema").asText(""),
                body.path("table").asText(""),
                body.path("column").asText("")));
    }
}
