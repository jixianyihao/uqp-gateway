package io.trino.cli.bd;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * HTTPS gateway speaking the Trino client protocol, as trino-client 484 parses it: query "q1" returns
 * {@code pages} pages of {@code rowsPerPage} rows (id bigint, name varchar). Also serves /uqp/v1/catalogs.
 */
final class FakeGateway
        implements AutoCloseable
{
    record Call(String method, String path, Map<String, String> headers, String body) {}

    static final String CATALOGS = "[{\"cid\":\"10\",\"catalog\":\"tpch\",\"catalogs\":[\"tpch\"],\"name\":\"trino_lakehouse\",\"engine\":\"TRINO\",\"dialect\":\"trino\"},"
            + "{\"cid\":\"10\",\"catalog\":\"memory\",\"catalogs\":[\"memory\"],\"name\":\"trino_lakehouse\",\"engine\":\"TRINO\",\"dialect\":\"trino\"},"
            + "{\"cid\":\"48\",\"catalog\":\"c48\",\"catalogs\":[\"c48\"],\"name\":\"mysql_biz_sales\",\"engine\":\"MYSQL\",\"dialect\":\"mysql\"},"
            + "{\"cid\":\"30\",\"catalog\":\"spark_default\",\"catalogs\":[\"spark_default\"],\"name\":\"spark_analytics\",\"engine\":\"SPARK\",\"dialect\":\"spark\"}]";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    final List<Call> calls = new CopyOnWriteArrayList<>();
    volatile int pages = 1;
    volatile int rowsPerPage = 10;
    volatile int textSize = 6;
    volatile int submitStatus = 200;
    volatile String submitBody = "";
    volatile int nextPageStatus = 200;
    volatile String nextPageBody = "";
    volatile boolean omitInitialData;
    volatile String errorName;
    volatile String errorMessage = "line 1:1: mismatched input";
    volatile String catalogsBody = CATALOGS;
    volatile boolean holdCatalogResponse;
    volatile int workspaceStatus = 200;
    volatile String workspaceQuery = "{}";
    volatile String workspaceList = "{\"queries\":[]}";
    volatile String workspaceRedirect;
    /** Pages from this one on are answered only after a DELETE arrived (or 10 s passed), like a slow backend. */
    volatile int slowFromPage = Integer.MAX_VALUE;
    final CountDownLatch deleted = new CountDownLatch(1);

    private final HttpsServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();

    FakeGateway()
            throws Exception
    {
        server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(TestCerts.serverContext()));
        server.createContext("/", this::handle);
        server.setExecutor(executor);
        server.start();
    }

    String url()
    {
        return "https://127.0.0.1:" + server.getAddress().getPort();
    }

    List<Call> calls(String method)
    {
        return calls.stream().filter(call -> call.method().equals(method)).collect(Collectors.toList());
    }

    Call submitted()
    {
        List<Call> posts = calls("POST");
        if (posts.size() != 1) {
            throw new AssertionError("expected one submission, got " + posts.size() + ": " + calls);
        }
        return posts.get(0);
    }

    static String pagePath(int page)
    {
        return "/v1/statement/executing/q1/" + page;
    }

    /** Value of the name column in row {@code id}: exactly {@code textSize} characters (at least 6). */
    String text(long id)
    {
        return ("v" + id + "-" + "x".repeat(textSize)).substring(0, textSize);
    }

    private void handle(HttpExchange exchange)
            throws IOException
    {
        Map<String, String> headers = new LinkedHashMap<>();
        exchange.getRequestHeaders().forEach((name, values) -> headers.put(name.toLowerCase(Locale.ROOT), String.join(",", values)));
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        calls.add(new Call(method, path, headers, body));
        if (path.startsWith("/ws/api/v1/cli/queries")) {
            if (workspaceRedirect != null) {
                exchange.getResponseHeaders().set("Location", workspaceRedirect);
            }
            boolean list = method.equals("GET") && path.equals("/ws/api/v1/cli/queries");
            send(exchange, workspaceStatus, list ? workspaceList : workspaceQuery);
        }
        else if (method.equals("POST") && path.equals("/v1/statement")) {
            if (submitStatus != 200) {
                send(exchange, submitStatus, submitBody);
            }
            else {
                send(exchange, 200, page(1));
            }
        }
        else if ((method.equals("GET") || method.equals("HEAD")) && path.startsWith("/v1/statement/executing/q1/")) {
            int page = Integer.parseInt(path.substring(path.lastIndexOf('/') + 1));
            if (nextPageStatus != 200) {
                send(exchange, nextPageStatus, nextPageBody);
                return;
            }
            if (page >= slowFromPage) {
                try {
                    deleted.await(10, TimeUnit.SECONDS);
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            send(exchange, 200, page(page));
        }
        else if (method.equals("DELETE")) {
            deleted.countDown();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        }
        else if (method.equals("GET") && path.equals("/uqp/v1/catalogs")) {
            if (holdCatalogResponse) {
                try {
                    deleted.await(12, TimeUnit.SECONDS);
                }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            send(exchange, 200, catalogsBody);
        }
        else {
            send(exchange, 404, "{\"code\":\"NOT_FOUND\",\"message\":\"no such path\"}");
        }
    }

    private String page(int page)
            throws IOException
    {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", "q1");
        json.put("infoUri", url() + "/ui/query.html?q1");
        if (errorName != null) {
            json.put("error", Map.of("message", errorMessage, "errorCode", 1, "errorName", errorName, "errorType", "USER_ERROR"));
            json.put("stats", stats("FAILED"));
            return MAPPER.writeValueAsString(json);
        }
        if (page < pages) {
            json.put("nextUri", url() + pagePath(page + 1));
        }
        if (page == 1 && omitInitialData) {
            json.put("stats", stats("QUEUED"));
            return MAPPER.writeValueAsString(json);
        }
        json.put("columns", List.of(
                Map.of("name", "id", "type", "bigint", "typeSignature", Map.of("rawType", "bigint", "arguments", List.of())),
                Map.of("name", "name", "type", "varchar", "typeSignature",
                        Map.of("rawType", "varchar", "arguments", List.of(Map.of("kind", "LONG", "value", Integer.MAX_VALUE))))));
        List<List<Object>> data = new ArrayList<>();
        for (int i = 1; i <= rowsPerPage; i++) {
            long id = (long) (page - 1) * rowsPerPage + i;
            data.add(List.of(id, text(id)));
        }
        json.put("data", data);
        json.put("stats", stats(page < pages ? "RUNNING" : "FINISHED"));
        return MAPPER.writeValueAsString(json);
    }

    private static Map<String, Object> stats(String state)
    {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("state", state);
        stats.put("queued", false);
        stats.put("scheduled", true);
        stats.put("nodes", 1);
        stats.put("totalSplits", 1);
        stats.put("completedSplits", 1);
        stats.put("elapsedTimeMillis", 42);
        return stats;
    }

    private static void send(HttpExchange exchange, int status, String body)
            throws IOException
    {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        if (exchange.getRequestMethod().equals("HEAD")) {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
            return;
        }
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Override
    public void close()
    {
        deleted.countDown();
        server.stop(0);
        executor.shutdownNow();
    }
}
