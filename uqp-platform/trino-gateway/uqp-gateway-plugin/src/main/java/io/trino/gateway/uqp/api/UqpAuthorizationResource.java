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
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.Map;

import static java.util.Objects.requireNonNull;

/** Reauthorizes a statement as the current caller. The fingerprint is for comparison only, never a credential. */
@Path("/uqp/v1/authorize")
@Produces(MediaType.APPLICATION_JSON)
public class UqpAuthorizationResource
{
    private final UqpProxyInterceptor interceptor;

    @Inject
    public UqpAuthorizationResource(UqpProxyInterceptor interceptor)
    {
        this.interceptor = requireNonNull(interceptor, "interceptor is null");
    }

    @POST
    @Consumes(MediaType.APPLICATION_JSON)
    public Response authorize(@Context HttpServletRequest request, Map<String, Object> body)
    {
        if (body == null || body.size() != 1 || !(body.get("sql") instanceof String sql) || sql.isBlank()) {
            return reply(400, Map.of("code", "INVALID_REQUEST", "message", "请仅提供非空的 SQL 字符串"));
        }
        try {
            return reply(200, interceptor.recheck(request, sql));
        }
        catch (WebApplicationException failure) {
            Response response = failure.getResponse();
            Map<?, ?> fields = response.getEntity() instanceof Map<?, ?> map ? map : Map.of();
            String code = fields.get("code") instanceof String value ? value : "AUTHORIZATION_DENIED";
            int status = response.getStatus();
            if (status == 403 && "USE_DEDICATED_GATEWAY".equals(code) && fields.get("dedicatedUrl") instanceof String url) {
                return reply(403, Map.of("code", code, "dedicatedUrl", url));
            }
            // Never echo a Trino result, a denied table name or an internal authorization error.
            if (status >= 500) {
                return reply(503, Map.of("code", code, "message", "暂时无法校验数据权限"));
            }
            return reply(status >= 400 ? status : 403, Map.of("code", code, "message", "未通过数据权限校验"));
        }
    }

    private static Response reply(int status, Map<String, Object> body)
    {
        Response.ResponseBuilder response = Response.status(status).header("Cache-Control", "no-store").entity(body);
        if (status == 401) {
            response.header("WWW-Authenticate", "Bearer");
        }
        return response.build();
    }
}
