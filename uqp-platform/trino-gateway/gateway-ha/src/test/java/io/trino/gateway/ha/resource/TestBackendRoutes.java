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
package io.trino.gateway.ha.resource;

import com.google.inject.Injector;
import io.airlift.bootstrap.Bootstrap;
import io.airlift.bootstrap.LifeCycleManager;
import io.airlift.http.server.testing.TestingHttpServer;
import io.airlift.http.server.testing.TestingHttpServerModule;
import io.airlift.jaxrs.JaxrsModule;
import io.airlift.json.JsonModule;
import io.airlift.node.testing.TestingNodeModule;
import io.trino.gateway.ha.config.DatabaseCacheConfiguration;
import io.trino.gateway.ha.config.ProxyBackendConfiguration;
import io.trino.gateway.ha.config.RoutingConfiguration;
import io.trino.gateway.ha.persistence.dao.GatewayBackend;
import io.trino.gateway.ha.persistence.dao.GatewayBackendDao;
import io.trino.gateway.ha.router.BackendLifecycleManager;
import io.trino.gateway.ha.router.BackendStateManager;
import io.trino.gateway.ha.router.HaGatewayManager;
import io.trino.gateway.ha.router.RoutingManager;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static io.airlift.jaxrs.JaxrsBinder.jaxrsBinder;
import static io.airlift.json.JsonCodec.jsonCodec;
import static io.airlift.json.JsonCodec.listJsonCodec;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

final class TestBackendRoutes
{
    private static final String URL = "http://127.0.0.1:8080";

    @Test
    void testActiveBackendsReflectEveryMutation()
            throws Exception
    {
        GatewayBackendDao dao = backendDao();
        Jdbi jdbi = mock(Jdbi.class);
        when(jdbi.onDemand(GatewayBackendDao.class)).thenReturn(dao);
        DatabaseCacheConfiguration cache = new DatabaseCacheConfiguration();
        cache.setEnabled(true);
        cache.setRefreshAfterWrite(null);
        HaGatewayManager backends = new HaGatewayManager(jdbi, new RoutingConfiguration(), cache);
        BackendLifecycleManager lifecycle = new BackendLifecycleManager(backends, mock(RoutingManager.class), mock(BackendStateManager.class));
        Injector injector = new Bootstrap(
                new TestingNodeModule("test", false),
                new TestingHttpServerModule("backend-test", 0),
                new JsonModule(),
                new JaxrsModule(),
                binder -> {
                    jaxrsBinder(binder).bindInstance(new GatewayResource(backends, lifecycle));
                    jaxrsBinder(binder).bindInstance(new HaGatewayResource(lifecycle));
                })
                .setRequiredConfigurationProperty("http-server.log.enabled", "false")
                .doNotInitializeLogging()
                .quiet()
                .initialize();
        try (HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).version(HttpClient.Version.HTTP_1_1).build()) {
            URI base = injector.getInstance(TestingHttpServer.class).getBaseUrl().resolve("/gateway/backend/");
            BackendApi api = new BackendApi(client, base);
            assertThat(api.active()).isEmpty();
            api.save("add", "adhoc");
            assertThat(api.active()).singleElement().satisfies(backend -> assertBackend(backend, "adhoc"));
            api.post("deactivate/probe", "");
            assertThat(api.active()).isEmpty();
            api.post("activate/probe", "");
            assertThat(api.active()).singleElement().satisfies(backend -> assertBackend(backend, "adhoc"));
            api.save("update", "etl");
            assertThat(api.active()).singleElement().satisfies(backend -> assertBackend(backend, "etl"));
            api.post("modify/delete", "probe");
            assertThat(api.active()).isEmpty();
        }
        finally {
            injector.getInstance(LifeCycleManager.class).stop();
        }
    }

    private static GatewayBackendDao backendDao()
    {
        GatewayBackendDao dao = mock(GatewayBackendDao.class);
        AtomicReference<List<GatewayBackend>> rows = new AtomicReference<>(List.of());
        GatewayBackend active = new GatewayBackend("probe", "adhoc", URL, URL, true, null);
        GatewayBackend inactive = new GatewayBackend("probe", "adhoc", URL, URL, false, null);
        GatewayBackend edited = new GatewayBackend("probe", "etl", URL, URL, true, null);
        when(dao.findAll()).thenAnswer(_ -> rows.get());
        when(dao.findFirstByName("probe")).thenAnswer(_ -> rows.get().stream().findFirst().orElse(null));
        doAnswer(store(rows, active)).when(dao).create("probe", "adhoc", URL, URL, true, null);
        doAnswer(store(rows, inactive)).when(dao).deactivate("probe");
        doAnswer(store(rows, active)).when(dao).activate("probe");
        doAnswer(store(rows, edited)).when(dao).update("probe", "etl", URL, URL, true, null);
        doAnswer(store(rows)).when(dao).deleteByName("probe");
        return dao;
    }

    private static Answer<Void> store(AtomicReference<List<GatewayBackend>> rows, GatewayBackend... updated)
    {
        return _ -> {
            rows.set(List.of(updated));
            return null;
        };
    }

    private static void assertBackend(ProxyBackendConfiguration backend, String group)
    {
        assertThat(backend.getName()).isEqualTo("probe");
        assertThat(backend.isActive()).isTrue();
        assertThat(backend.getRoutingGroup()).isEqualTo(group);
        assertThat(backend.getProxyTo()).isEqualTo(URL);
    }

    private record BackendApi(HttpClient client, URI base)
    {
        List<ProxyBackendConfiguration> active()
                throws IOException, InterruptedException
        {
            return listJsonCodec(ProxyBackendConfiguration.class).fromJson(send(HttpRequest.newBuilder(base.resolve("active")).GET()));
        }

        void save(String action, String group)
                throws IOException, InterruptedException
        {
            String json = """
                    {"name":"probe","proxyTo":"%s/","routingGroup":"%s","active":true}
                    """.formatted(URL, group);
            ProxyBackendConfiguration saved = jsonCodec(ProxyBackendConfiguration.class).fromJson(post("modify/" + action, json));
            assertThat(saved.getName()).isEqualTo("probe");
            assertThat(saved.getRoutingGroup()).isEqualTo(group);
            assertThat(saved.getProxyTo()).isEqualTo(URL + "/");
        }

        String post(String path, String body)
                throws IOException, InterruptedException
        {
            return send(HttpRequest.newBuilder(base.resolve(path))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)));
        }

        private String send(HttpRequest.Builder request)
                throws IOException, InterruptedException
        {
            HttpResponse<String> response = client.send(request.timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as("%s %s", response.uri(), response.body()).isEqualTo(200);
            return response.body();
        }
    }
}
