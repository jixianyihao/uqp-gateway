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
package io.trino.gateway.uqp.spi;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.trino.gateway.uqp.config.UqpAnalyticConfigStore;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.config.UqpModels.AccountType;
import io.trino.gateway.uqp.config.UqpModels.AnalyticSnapshot;
import io.trino.gateway.uqp.config.UqpModels.EnterpriseIdentity;
import io.trino.gateway.uqp.config.UqpModels.TableAccess;
import io.trino.gateway.uqp.config.UqpModels.TableGrantResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class TestDefaultAccessAuthorizer
{
    private final AtomicInteger hrStatus = new AtomicInteger(200);
    private final AtomicInteger rolesStatus = new AtomicInteger(200);
    private final AtomicLong nanos = new AtomicLong();
    private HttpServer server;
    private DefaultAccessAuthorizer authorizer;

    @BeforeEach
    void setUp()
            throws IOException
    {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/hr/employees/", exchange -> respond(exchange, hrStatus.get(), "{\"employeeId\":\"E1\",\"deptPath\":[\"D0\",\"D1\",null]}"));
        server.createContext("/authz/accounts/", exchange -> respond(exchange, rolesStatus.get(), "{\"roles\":[\"r_vip\"]}"));
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        UqpConfig config = UqpConfig.fromProperties(Map.of("uqp.identity.hr.url", base + "/hr", "uqp.authz.url", base + "/authz"));
        UqpAnalyticConfigStore store = mock(UqpAnalyticConfigStore.class);
        when(store.getSnapshot()).thenReturn(AnalyticSnapshot.EMPTY);
        authorizer = new DefaultAccessAuthorizer(config, store, nanos::get);
    }

    @AfterEach
    void tearDown()
    {
        server.stop(0);
    }

    @Test
    void aFailedLookupIsRetriedWithinSecondsNotMinutes()
    {
        // One authz timeout used to put the account in the wrong resource group for 5 minutes
        rolesStatus.set(500);
        EnterpriseIdentity degraded = resolve();
        assertThat(degraded.dataRoles()).isEmpty();

        rolesStatus.set(200);
        advance(Duration.ofSeconds(11));
        EnterpriseIdentity recovered = resolve();
        assertThat(recovered.dataRoles()).containsExactly("r_vip");
        assertThat(recovered.deptPath()).containsExactly("D0", "D1");
    }

    @Test
    void theLastCompleteIdentityIsKeptWhileLookupsFail()
    {
        EnterpriseIdentity good = resolve();
        assertThat(good.dataRoles()).containsExactly("r_vip");

        advance(Duration.ofMinutes(6));
        hrStatus.set(503);
        rolesStatus.set(503);
        assertThat(resolve()).isEqualTo(good);

        // HR not knowing the account is an answer, not a failure
        hrStatus.set(404);
        rolesStatus.set(200);
        advance(Duration.ofSeconds(11));
        EnterpriseIdentity unknownInHr = resolve();
        assertThat(unknownInHr.deptPath()).isEmpty();
        assertThat(unknownInHr.dataRoles()).containsExactly("r_vip");
        hrStatus.set(503);
        advance(Duration.ofSeconds(11));
        assertThat(resolve()).isEqualTo(unknownInHr);
    }

    @Test
    void aCompleteIdentityIsReusedForMinutes()
    {
        EnterpriseIdentity first = resolve();
        hrStatus.set(503);
        rolesStatus.set(503);
        advance(Duration.ofMinutes(4));
        assertThat(resolve()).isEqualTo(first);
        assertThat(first.employeeId()).isEqualTo("E1");
        assertThat(Set.copyOf(first.deptPath())).isEqualTo(Set.of("D0", "D1"));
        assertThat(first.workload()).isEqualTo("ADHOC");
        assertThat(List.copyOf(first.dataRoles())).containsExactly("r_vip");
    }

    private EnterpriseIdentity resolve()
    {
        return authorizer.resolveIdentity("alice", AccountType.PERSON, "ADHOC");
    }

    @Test
    void cachedResourceIdentityDoesNotExtendDataAccessWhenTheAuthorityIsOffline()
            throws IOException
    {
        server.createContext("/authz/table-grants", exchange -> respond(exchange, 200, """
                {"grants":[{"permissionName":"lake","schema":"sales","table":"orders","read":["r_vip"],"write":["r_admin"]}]}
                """));
        EnterpriseIdentity identity = resolve();
        TableAccess read = new TableAccess("lake", "sales", "orders", false);
        TableAccess write = new TableAccess("lake", "sales", "orders", true);
        var decision = authorizer.authorizeTables(identity, List.of(read, write));
        assertThat(decision.allowed()).isFalse();
        assertThat(decision.deniedTables()).containsExactly("lake.sales.orders(WRITE)");
        assertThat(decision.results()).containsExactly(
                new TableGrantResult("lake.sales.orders", false, true, List.of("r_vip")),
                new TableGrantResult("lake.sales.orders", true, false, List.of()));

        rolesStatus.set(503);
        advance(Duration.ofSeconds(61));
        assertThat(resolve().dataRoles()).containsExactly("r_vip");
        assertThatThrownBy(() -> authorizer.authorizeTables(identity, List.of(read))).isInstanceOf(IOException.class);
        rolesStatus.set(200);
        assertThat(authorizer.authorizeTables(identity, List.of(read)).allowed()).isTrue();
    }

    @Test
    void responsesAndCachedGrantsMatchTheExactRequestedTable()
            throws IOException
    {
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/authz/table-grants", exchange -> {
            requests.incrementAndGet();
            respond(exchange, 200, """
                    {"grants":[{"permissionName":"c48","schema":"A.B","table":"Orders","read":["r_vip"],"write":[]}]}
                    """);
        });
        EnterpriseIdentity identity = resolve();
        TableAccess granted = new TableAccess("c48", "A.B", "Orders", false);
        TableAccess differentCase = new TableAccess("c48", "A.B", "orders", false);
        TableAccess differentParts = new TableAccess("c48", "A", "B.Orders", false);

        assertThat(authorizer.authorizeTables(identity, List.of(differentCase)).allowed()).isFalse();
        assertThat(authorizer.authorizeTables(identity, List.of(granted)).allowed()).isTrue();
        assertThat(requests.get()).isEqualTo(2); // the unsolicited table in the first response was not cached
        assertThat(authorizer.authorizeTables(identity, List.of(granted)).allowed()).isTrue();
        assertThat(requests.get()).isEqualTo(2);
        var combined = authorizer.authorizeTables(identity, List.of(granted, differentCase, differentParts));
        assertThat(combined.allowed()).isFalse();
        assertThat(combined.deniedTables()).containsExactly("c48.\"A.B\".orders(READ)", "c48.A.\"B.Orders\"(READ)");
    }

    private void advance(Duration duration)
    {
        nanos.addAndGet(duration.toNanos());
    }

    private static void respond(HttpExchange exchange, int status, String body)
            throws IOException
    {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
