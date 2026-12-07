/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.gateway.uqp.api;

import com.google.inject.Inject;
import io.trino.gateway.uqp.auth.UqpAuthService;
import io.trino.gateway.uqp.auth.UqpAuthService.AuthFailureException;
import io.trino.gateway.uqp.auth.UqpForwardJwtSigner;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpConfig.Mode;
import jakarta.annotation.Priority;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.PreMatching;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static java.util.Objects.requireNonNull;

/**
 * Path allowlist in front of everything else (HLD 3.1, LLD 2.1). Upstream's own web UI, query history, login and
 * other APIs are closed; upstream backend management is open only to the console's service account (HLD 3.3).
 */
@PreMatching
@Priority(900)
public class UqpPathGuardFilter
        implements ContainerRequestFilter
{
    enum Access
    {
        OPEN,
        CONSOLE_ADMIN,
        DENIED
    }

    private static final Set<String> PROBE_PATHS = Set.of("/trino-gateway/livez", "/trino-gateway/readyz", "/uqp/readyz", "/v1/info");

    private final UqpConfig config;
    private final UqpAuthService authService;

    @Context
    private HttpServletRequest servletRequest;

    @Inject
    public UqpPathGuardFilter(UqpConfig config, UqpAuthService authService)
    {
        this.config = requireNonNull(config, "config is null");
        this.authService = requireNonNull(authService, "authService is null");
    }

    @Override
    public void filter(ContainerRequestContext ctx)
    {
        filter(ctx, servletRequest);
    }

    void filter(ContainerRequestContext ctx, HttpServletRequest request)
    {
        String rawPath = ctx.getUriInfo().getRequestUri().getRawPath();
        String method = ctx.getMethod();
        Access access = isWellFormed(rawPath) ? access(config.mode(), config.servingHttpApiEnabled(), method, rawPath) : Access.DENIED;
        switch (access) {
            case OPEN -> {}
            case CONSOLE_ADMIN -> requireConsoleAdmin(ctx, request);
            case DENIED -> deny(ctx, method, rawPath);
        }
    }

    // HLD 3.1: no "..", "//", "%" or ";", and no "." segment, so every allowed path has a single spelling
    static boolean isWellFormed(String rawPath)
    {
        return rawPath != null
                && rawPath.startsWith("/")
                && !rawPath.contains("..")
                && !rawPath.contains("//")
                && !rawPath.contains("%")
                && !rawPath.contains(";")
                && !rawPath.contains("/./")
                && !rawPath.endsWith("/.");
    }

    static Access access(Mode mode, boolean servingHttpApi, String method, String path)
    {
        if ("GET".equals(method) && PROBE_PATHS.contains(path)) {
            return Access.OPEN;
        }
        // Trino protocol: submission only on the exact path (the interceptor governs it); paging, cancel and heartbeat
        // only on Trino's URI shape, where the random slug in the URI is the credential
        if ("POST".equals(method) && "/v1/statement".equals(path)) {
            return Access.OPEN;
        }
        if (UqpForwardJwtSigner.isPagingRequest(method, path)) {
            return Access.OPEN;
        }
        return mode == Mode.SERVING ? servingAccess(servingHttpApi, method, path) : analyticAccess(method, path);
    }

    private static Access servingAccess(boolean httpApi, String method, String path)
    {
        // The website uses the Trino protocol; its own JSON API stays closed unless uqp.serving.http-api.enabled
        if (!httpApi) {
            return Access.DENIED;
        }
        if ("POST".equals(method) && ("/uqp/v1/query/sync".equals(path) || "/uqp/v1/query/async".equals(path))) {
            return Access.OPEN;
        }
        if (("GET".equals(method) || "DELETE".equals(method)) && path.startsWith("/uqp/v1/query/async/")) {
            return Access.OPEN;
        }
        return Access.DENIED;
    }

    private static Access analyticAccess(String method, String path)
    {
        // These endpoints authenticate the caller themselves
        if ("POST".equals(method) && ("/uqp/v1/token".equals(path) || "/uqp/v1/usage/reset".equals(path)
                || "/uqp/v1/slots/release".equals(path) || "/uqp/v1/queries/cancel".equals(path))) {
            return Access.OPEN;
        }
        if ("GET".equals(method) && ("/uqp/v1/catalogs".equals(path) || "/uqp/v1/usage".equals(path))) {
            return Access.OPEN;
        }
        // Upstream registers backends here with no authentication of its own, so only the console's account may call it
        if (path.startsWith("/gateway/backend/")) {
            return Access.CONSOLE_ADMIN;
        }
        // Everything else upstream serves (web UI, query history, login and OAuth, /api, /entity, /metrics) stays closed
        return Access.DENIED;
    }

    private void requireConsoleAdmin(ContainerRequestContext ctx, HttpServletRequest request)
    {
        try {
            authService.authenticateConsoleAdmin(request);
        }
        catch (AuthFailureException e) {
            authService.publishRejected(request, e);
            ctx.abortWith(e.toResponse());
        }
    }

    private static void deny(ContainerRequestContext ctx, String method, String path)
    {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "PATH_DENIED");
        body.put("message", "网关不开放这个请求：" + method + " " + path);
        ctx.abortWith(Response.status(Response.Status.FORBIDDEN)
                .type(MediaType.APPLICATION_JSON_TYPE)
                .entity(body)
                .build());
    }
}
