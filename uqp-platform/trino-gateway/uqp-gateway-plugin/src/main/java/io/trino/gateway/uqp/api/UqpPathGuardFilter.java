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
 * Path allowlist in front of everything else. Upstream's own web UI, query history, login and
 * other APIs are closed; upstream backend management is open only to the console's service account.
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

    private final UqpAuthService authService;

    @Context
    private HttpServletRequest servletRequest;

    @Inject
    public UqpPathGuardFilter(UqpConfig config, UqpAuthService authService)
    {
        requireNonNull(config, "config is null");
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
        Access access = isWellFormed(rawPath) ? access(method, rawPath) : Access.DENIED;
        switch (access) {
            case OPEN -> {}
            case CONSOLE_ADMIN -> requireConsoleAdmin(ctx, request);
            case DENIED -> deny(ctx, method, rawPath);
        }
    }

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

    static Access access(String method, String path)
    {
        if ("GET".equals(method) && PROBE_PATHS.contains(path)) {
            return Access.OPEN;
        }
        if ("POST".equals(method) && "/v1/statement".equals(path)) {
            return Access.OPEN;
        }
        if (UqpForwardJwtSigner.isPagingRequest(method, path)) {
            return Access.OPEN;
        }
        if ("POST".equals(method) && ("/uqp/v1/token".equals(path) || "/uqp/v1/authorize".equals(path) || "/uqp/v1/usage/reset".equals(path)
                || "/uqp/v1/slots/release".equals(path) || "/uqp/v1/queries/cancel".equals(path))) {
            return Access.OPEN;
        }
        if ("GET".equals(method) && ("/uqp/v1/catalogs".equals(path) || "/uqp/v1/usage".equals(path))) {
            return Access.OPEN;
        }
        if (path.startsWith("/gateway/backend/")) {
            return Access.CONSOLE_ADMIN;
        }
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
