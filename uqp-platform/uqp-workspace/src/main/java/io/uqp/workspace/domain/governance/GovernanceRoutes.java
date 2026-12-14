package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.http.Context;
import io.javalin.router.JavalinDefaultRoutingApi;
import io.uqp.workspace.ConsoleInternalClient;
import io.uqp.workspace.auth.WorkspaceAuth;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;

import java.util.Map;

import static io.uqp.workspace.support.RouteSupport.*;

/**
 * REST routes for OAuth2.0 Principal Registry ({@code ws_principal}) and Unified Data Approvals ({@code ws_approval}).
 */
public final class GovernanceRoutes
{
    private final WorkspaceAuth auth;
    private final PrincipalStore principalStore;
    private final ApprovalStore approvalStore;
    private final ApprovalService approvalService;
    private final ConsoleInternalClient consoleClient;
    private final String defaultOidcIssuer;

    public GovernanceRoutes(
            WorkspaceAuth auth,
            PrincipalStore principalStore,
            ApprovalStore approvalStore,
            ApprovalService approvalService,
            ConsoleInternalClient consoleClient,
            String defaultOidcIssuer)
    {
        this.auth = auth;
        this.principalStore = principalStore;
        this.approvalStore = approvalStore;
        this.approvalService = approvalService;
        this.consoleClient = consoleClient;
        this.defaultOidcIssuer = defaultOidcIssuer;
    }

    public void register(JavalinDefaultRoutingApi app)
    {
        app.get("/ws/api/v1/governance/config", this::governanceConfig);

        /* ---- OAuth2.0 Principals (Users + Service Principals) ---- */
        app.get("/ws/api/v1/principals", this::listPrincipals);
        app.post("/ws/api/v1/principals/service", this::createServicePrincipal);
        app.put("/ws/api/v1/principals/{id}/owner", this::transferOwner);
        app.put("/ws/api/v1/principals/{id}/status", this::updateStatus);

        /* ---- Unified Data Approval Gate (DDL / Ingestion / Export / ETL Release) ---- */
        app.get("/ws/api/v1/etl/repositories", ctx ->
                ctx.json(approvalService.repositories(requireUser(auth, ctx), ctx.queryParam("jobId"))));
        app.post("/ws/api/v1/approvals/{id}/sync", ctx ->
                ctx.json(approvalService.syncGit(requireUser(auth, ctx), ctx.pathParam("id"))));
        app.get("/ws/api/v1/approvals", this::listApprovals);
        app.post("/ws/api/v1/approvals", this::submitApproval);
        app.get("/ws/api/v1/approvals/{id}", this::getApproval);
        app.get("/ws/api/v1/approvals/{id}/etl-review", ctx -> {
            ctx.header("Cache-Control", "private, no-store");
            ctx.json(approvalStore.etlReview(requireUser(auth, ctx), ctx.pathParam("id")));
        });
        app.post("/ws/api/v1/approvals/{id}/approve", this::approve);
        app.post("/ws/api/v1/approvals/{id}/reject", this::reject);
        app.post("/ws/api/v1/approvals/{id}/withdraw", this::withdraw);
        app.post("/ws/api/v1/approvals/{id}/execute", this::execute);
        app.post("/ws/api/v1/approvals/oa-callback", this::oaCallback);
    }

    private void governanceConfig(Context ctx)
    {
        requireUser(auth, ctx);
        ctx.json(approvalService.publicConfig());
    }

    private void listPrincipals(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        principalStore.ensureUserPrincipal(u, defaultOidcIssuer);
        if (consoleClient != null) {
            try {
                principalStore.syncConsoleServiceAccounts(u.tenant(), defaultOidcIssuer, consoleClient.fetchServiceAccounts(u.tenant()));
            }
            catch (Exception ignored) {
                // Best-effort sync from Console authoritative uqp_service_account list
            }
        }
        ctx.json(Map.of("principals", principalStore.listPrincipals(u.tenant(), ctx.queryParam("kind"))));
    }

    private void createServicePrincipal(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.status(201).json(principalStore.createServicePrincipal(u, defaultOidcIssuer, parseBody(ctx)));
    }

    private void transferOwner(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        JsonNode body = parseBody(ctx);
        ctx.json(principalStore.transferOwner(u, ctx.pathParam("id"), body.path("ownerPrincipalId").asText("")));
    }

    private void updateStatus(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        JsonNode body = parseBody(ctx);
        ctx.json(principalStore.updateStatus(u, ctx.pathParam("id"), body.path("status").asText("")));
    }

    private void listApprovals(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(Map.of(
                "approvals", approvalStore.list(u, ctx.queryParam("scope"), ctx.queryParam("kind"), ctx.queryParam("status")),
                "config", approvalService.publicConfig()));
    }

    private void submitApproval(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.status(201).json(approvalService.submit(u, clientIp(ctx), parseBody(ctx)));
    }

    private void getApproval(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(approvalStore.get(u, ctx.pathParam("id")));
    }

    private void approve(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(approvalService.decide(u, clientIp(ctx), ctx.pathParam("id"), true, parseBody(ctx).path("comment").asText("")));
    }

    private void reject(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(approvalService.decide(u, clientIp(ctx), ctx.pathParam("id"), false, parseBody(ctx).path("comment").asText("")));
    }

    private void withdraw(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(approvalService.withdraw(u, clientIp(ctx), ctx.pathParam("id")));
    }

    private void execute(Context ctx)
    {
        AuthenticatedUser u = requireUser(auth, ctx);
        ctx.json(approvalService.execute(u, clientIp(ctx), ctx.pathParam("id")));
    }

    private void oaCallback(Context ctx)
    {
        ctx.json(approvalService.handleExternalOaCallback(ctx.header("X-Uqp-Signature"), ctx.body()));
    }
}
