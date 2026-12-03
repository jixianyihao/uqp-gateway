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
import io.trino.gateway.uqp.auth.UqpForwardJwtSigner;
import io.trino.gateway.uqp.config.UqpAnalyticConfigStore;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpConfig.Mode;
import io.trino.gateway.uqp.config.UqpServingSnapshotStore;
import jakarta.annotation.Nullable;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.LinkedHashMap;
import java.util.Map;

import static java.util.Objects.requireNonNull;

@Path("/uqp")
@Produces(MediaType.APPLICATION_JSON)
public class UqpHealthResource
{
    private final UqpConfig config;
    private final UqpAuthService authService;
    private final UqpForwardJwtSigner forwardJwtSigner;
    @Nullable
    private final UqpAnalyticConfigStore analyticStore;
    @Nullable
    private final UqpServingSnapshotStore servingStore;

    @Inject
    public UqpHealthResource(
            UqpConfig config,
            UqpAuthService authService,
            UqpForwardJwtSigner forwardJwtSigner,
            @Nullable UqpAnalyticConfigStore analyticStore,
            @Nullable UqpServingSnapshotStore servingStore)
    {
        this.config = requireNonNull(config, "config is null");
        this.authService = requireNonNull(authService, "authService is null");
        this.forwardJwtSigner = requireNonNull(forwardJwtSigner, "forwardJwtSigner is null");
        this.analyticStore = analyticStore;
        this.servingStore = servingStore;
    }

    @GET
    @Path("/readyz")
    public Response readyz()
    {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("mode", config.mode().name());
        boolean keysOk = authService.hasConsolePublicKeys() && forwardJwtSigner.isReady();
        status.put("keysReady", keysOk);

        boolean dataReady;
        if (config.mode() == Mode.SERVING) {
            // Only a snapshot that passed validation is ever in use (console, cache on the volume, or seed)
            dataReady = servingStore != null && servingStore.isLoaded();
            status.put("snapshotReady", dataReady);
            status.put("snapshotVersion", dataReady ? servingStore.getSnapshot().version() : "none");
            status.put("snapshotSource", servingStore != null ? servingStore.getSource().map(Enum::name).orElse("none") : "none");
            status.put("snapshotAgeSeconds", servingStore != null ? servingStore.getSnapshotAgeSeconds() : -1);
        }
        else {
            dataReady = analyticStore != null && analyticStore.isLoaded();
            status.put("configReady", dataReady);
            status.put("configAgeSeconds", analyticStore != null ? analyticStore.getConfigAgeSeconds() : -1);
        }

        boolean ready = keysOk && dataReady;
        status.put("ready", ready);
        return Response.status(ready ? Response.Status.OK : Response.Status.SERVICE_UNAVAILABLE)
                .entity(status)
                .build();
    }
}
