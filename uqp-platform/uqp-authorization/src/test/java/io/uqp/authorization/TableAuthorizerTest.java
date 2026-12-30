package io.uqp.authorization;

import com.sun.net.httpserver.HttpServer;
import io.uqp.authorization.TableAuthorizer.Access;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TableAuthorizerTest
{
    private static final Access SOURCE = new Access("lake", "a.b", "orders", false);
    private static final Access TARGET = new Access("lake", "a.b", "daily", true);
    private static final String GRANT = """
            {"permissionName":"lake","schema":"a.b","table":"orders","read":["analyst"],"write":[]}
            """;
    private final AtomicLong clock = new AtomicLong();
    private final AtomicInteger grantCalls = new AtomicInteger();
    private final HttpClient client = HttpClient.newHttpClient();
    private volatile String grants = """
            {"grants":[%s,{"permissionName":"lake","schema":"a.b","table":"daily","write":["etl"]}]}
            """.formatted(GRANT);
    private volatile String alice = """
            {"roles":["etl","analyst"]}
            """;
    private HttpServer server;
    private TableAuthorizer auth;

    @BeforeEach
    void start()
            throws IOException
    {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/authz/", exchange -> {
            String response = switch (exchange.getRequestURI().getPath()) {
                case "/authz/accounts/alice/data-roles" -> alice;
                case "/authz/accounts/bob/data-roles" -> "{\"roles\":[\"etl\"]}";
                case "/authz/table-grants" -> {
                    grantCalls.incrementAndGet();
                    yield grants;
                }
                default -> "";
            };
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                byte[] bytes = response.getBytes(UTF_8);
                exchange.sendResponseHeaders(bytes.length == 0 ? 503 : 200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        auth = new TableAuthorizer(client, "http://127.0.0.1:" + server.getAddress().getPort() + "/authz/",
                Duration.ofSeconds(3), 100, clock::get);
    }

    @AfterEach
    void stop()
    {
        server.stop(0);
        client.close();
    }

    @Test
    void readAndWriteAreIndependentEvenForTheSameTable()
            throws IOException
    {
        var results = auth.authorize("alice", List.of(SOURCE, TARGET, new Access("lake", "a.b", "orders", true)));
        assertEquals(List.of("analyst"), results.getFirst().matchedRoles());
        assertEquals(List.of("etl"), results.get(1).matchedRoles());
        assertFalse(results.getLast().allowed());
        assertFalse(auth.authorize("bob", List.of(SOURCE)).getFirst().allowed());
        assertEquals(1, grantCalls.get());
    }

    @Test
    void incompleteResponseAndConflictingDuplicatesAreNeverGrants()
            throws IOException
    {
        var results = auth.authorize("alice", List.of(new Access("lake", "a", "b.orders", false), TARGET));
        assertFalse(results.getFirst().allowed());
        assertTrue(results.getLast().allowed());
        grants = "{\"grants\":[" + GRANT + "," + GRANT.replace("analyst", "other") + "]}";
        assertFalse(auth.authorize("alice", List.of(SOURCE)).getFirst().allowed());
        assertEquals(2, grantCalls.get());
    }

    @Test
    void expiresBothCachesAndNeverUsesStaleRolesAfterFailure()
            throws IOException
    {
        assertTrue(auth.authorize("alice", List.of(SOURCE)).getFirst().allowed());
        clock.set(Duration.ofSeconds(61).toNanos());
        alice = "";
        assertThrows(IOException.class, () -> auth.authorize("alice", List.of(SOURCE)));
        alice = "{\"roles\":[\"etl\"]}";
        assertFalse(auth.authorize("alice", List.of(SOURCE)).getFirst().allowed());
        assertEquals(2, grantCalls.get());
    }

    @Test
    void invalidRepliesAndMissingServiceFailClosed()
            throws IOException
    {
        var offline = new TableAuthorizer(client, "", Duration.ofSeconds(1), 100);
        assertTrue(offline.authorize("alice", List.of()).isEmpty());
        assertThrows(IOException.class, () -> offline.authorize("alice", List.of(SOURCE)));
        assertThrows(IOException.class, () -> auth.authorize("", List.of(SOURCE)));
        alice = "{\"roles\":[1]}";
        assertThrows(IOException.class, () -> auth.authorize("alice", List.of(SOURCE)));
        alice = "{\"roles\":[\"analyst\"]}";
        for (String invalid : List.of("{}", "[", "{\"grants\":{},\"grants\":[]}",
                "{\"grants\":[" + GRANT.replace("[\"analyst\"]", "\"analyst\"") + "]}")) {
            grants = invalid;
            assertThrows(IOException.class, () -> auth.authorize("alice", List.of(SOURCE)));
        }
    }

    @Test
    void cachesNegativeGrantsAndSupportsExplicitInvalidation()
            throws IOException
    {
        Access missing = new Access("lake", "a.b", "unlisted", false);
        assertFalse(auth.authorize("alice", List.of(missing)).getFirst().allowed());
        assertFalse(auth.authorize("alice", List.of(missing)).getFirst().allowed());
        assertEquals(1, grantCalls.get(), "missing table grant should be negative-cached");

        auth.invalidateTable("lake", "a.b", "unlisted");
        assertFalse(auth.authorize("alice", List.of(missing)).getFirst().allowed());
        assertEquals(2, grantCalls.get(), "invalidated table should trigger re-fetch");

        auth.invalidateAccount("alice");
        alice = "{\"roles\":[]}";
        assertFalse(auth.authorize("alice", List.of(SOURCE)).getFirst().allowed());
    }

    @Test
    void jsonNullRoleListIsTreatedAsEmptyRatherThanServiceFailure()
            throws IOException
    {
        grants = """
                {"grants":[{"permissionName":"lake","schema":"a.b","table":"orders","read":["analyst"],"write":null}]}
                """;
        var results = auth.authorize("alice", List.of(SOURCE, new Access("lake", "a.b", "orders", true)));
        assertTrue(results.getFirst().allowed());
        assertFalse(results.getLast().allowed());
    }
}
