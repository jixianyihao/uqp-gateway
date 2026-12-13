package io.uqp.console;

import com.fasterxml.jackson.databind.JsonNode;
import io.javalin.Javalin;
import io.javalin.testtools.JavalinTest;
import io.uqp.console.auth.AccessGuard;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.auth.InternalTokens;
import io.uqp.console.auth.SessionService;
import io.uqp.console.clients.EnterpriseDirectory;
import io.uqp.console.clients.GatewayClient;
import io.uqp.console.clients.SsoClient;
import io.uqp.console.http.Json;
import io.uqp.console.http.WebServer;
import io.uqp.console.tenant.TrinoBackstopWriter;
import io.uqp.console.tenant.TrinoInfoClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every governance API call in the unified SPA (uqp-sql-editor/src/pages/GovernancePortalPage.tsx and its imported
 * governance modules) must reach a real session route of uqp-console with the same method, never an internal endpoint.
 */
class UiApiContractTest
{
    private static final Pattern API_CALL = Pattern.compile("api\\.(get|post|put|del)(?:<[^>()]*>)?\\(\\s*(['`])((?:(?!\\2).)*)\\2");
    private static final Pattern RAW_CALL = Pattern.compile("request(?:<[^>()]*>)?\\(\\s*'(GET|POST|PUT|DELETE)'\\s*,\\s*(['`])((?:(?!\\2).)*)\\2");
    /** {@code import ... from './x'} and {@code import('./pages/XPage')}. */
    private static final Pattern IMPORT = Pattern.compile("(?:\\bfrom\\s*|\\bimport\\s*\\(\\s*)'(\\.{1,2}/[^']+)'");
    private static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @TempDir
    static Path noTokens;

    record Call(String file, String method, String path) {}

    /**
     * The console's real routes behind the real access check. Callers are anonymous, so a session route answers 401
     * LOGIN_REQUIRED and an internal one 401 UNAUTHORIZED before any handler runs; registering touches no database or key file.
     */
    private static Javalin console()
    {
        ConsoleConfig config = new ConsoleConfig(8443, "jdbc:postgresql://db/uqp_gateway", "u", "p", "jdbc:postgresql://db/trino_rg", "rg", "p", Path.of("mk"), Path.of("sign"), "c1",
                Path.of("tls.crt"), Path.of("tls.key"), Path.of("tokens"), "https://gw:8443", Path.of("ca.crt"), "http://sso", "uqp-gateway",
                "", "", Set.of("vip_admin"), ZoneOffset.ofHours(8), 30, false);
        HttpClient http = HttpClient.newHttpClient();
        SessionService sessions = new SessionService(() -> new byte[32], config.admins(), Clock.systemUTC());
        AccessGuard guard = new AccessGuard(sessions, new InternalTokens(noTokens, Clock.systemUTC()), a -> new ConsoleUser(a, false, Set.of()));
        return WebServer.create(guard::check, router -> ConsoleApp.routes(router, config, null, new SecretCrypto(Path.of("mk")), null,
                new GatewayClient(config.gatewayAnalyticUrl(), http, null), sessions, new SsoClient(config.ssoIntrospectUrl(), config.ssoAudience(), http),
                new EnterpriseDirectory("", "", http), new TrinoBackstopWriter(null, null, null, 1, new TrinoInfoClient(http))), _ -> {});
    }

    private static HttpResponse<String> send(String origin, String method, String path)
            throws Exception
    {
        return CLIENT.send(HttpRequest.newBuilder(URI.create(origin + path)).method(method, HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    static Path uiSourceRoot()
    {
        for (Path candidate : List.of(
                Path.of("../uqp-sql-editor/src"),
                Path.of("uqp-sql-editor/src"),
                Path.of("web/src"),
                Path.of("uqp-console/web/src"))) {
            if (Files.isDirectory(candidate)) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        throw new IllegalStateException("Cannot locate unified frontend src directory from " + Path.of("").toAbsolutePath());
    }

    static Path governanceEntry(Path src)
    {
        Path portal = src.resolve("pages/GovernancePortalPage.tsx").normalize();
        if (Files.isRegularFile(portal)) {
            return portal;
        }
        return src.resolve("App.tsx").normalize();
    }

    private static Path resolveModule(Path fromFile, String specifier)
    {
        if (specifier.endsWith(".css")) {
            return null;
        }
        Path base = fromFile.getParent().resolve(specifier).normalize();
        if (Files.isRegularFile(base)) {
            return base;
        }
        for (String ext : List.of(".tsx", ".ts")) {
            Path withExt = fromFile.getParent().resolve(specifier + ext).normalize();
            if (Files.isRegularFile(withExt)) {
                return withExt;
            }
        }
        for (String idx : List.of("index.tsx", "index.ts")) {
            Path idxPath = base.resolve(idx).normalize();
            if (Files.isRegularFile(idxPath)) {
                return idxPath;
            }
        }
        throw new AssertionError(fromFile + " imports a missing module " + specifier);
    }

    /**
     * The governance modules the unified UI can load: GovernancePortalPage.tsx (or legacy App.tsx) and everything it imports,
     * statically or as a lazy page.
     */
    static List<Path> uiModules(Path src)
            throws IOException
    {
        Set<Path> seen = new TreeSet<>();
        Deque<Path> todo = new ArrayDeque<>(List.of(governanceEntry(src)));
        while (!todo.isEmpty()) {
            Path file = todo.poll();
            if (!seen.add(file)) {
                continue;
            }
            Matcher m = IMPORT.matcher(Files.readString(file, StandardCharsets.UTF_8));
            while (m.find()) {
                Path target = resolveModule(file, m.group(1));
                if (target != null) {
                    todo.add(target);
                }
            }
        }
        return List.copyOf(seen);
    }

    static List<Call> uiCalls()
            throws IOException
    {
        Path src = uiSourceRoot();
        List<Call> calls = new ArrayList<>();
        for (Path file : uiModules(src)) {
            String tsx = Files.readString(file, StandardCharsets.UTF_8);
            String name = src.relativize(file).toString().replace('\\', '/');
            Matcher m = API_CALL.matcher(tsx);
            while (m.find()) {
                String method = switch (m.group(1)) {
                    case "get" -> "GET";
                    case "post" -> "POST";
                    case "put" -> "PUT";
                    default -> "DELETE";
                };
                calls.add(new Call(name, method, path(m.group(3))));
            }
            Matcher raw = RAW_CALL.matcher(tsx);
            while (raw.find()) {
                calls.add(new Call(name, raw.group(1), path(raw.group(3))));
            }
        }
        return calls;
    }

    /** {@code /api/v1/x/${enc(a)}/y${query({...})}} becomes {@code /api/v1/x/p/y}: values after '/' are one segment, the rest is the query. */
    static String path(String literal)
    {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < literal.length()) {
            if (literal.startsWith("${", i)) {
                int depth = 0;
                int j = i + 2;
                for (; j < literal.length(); j++) {
                    char c = literal.charAt(j);
                    if (c == '{') {
                        depth++;
                    }
                    else if (c == '}') {
                        if (depth == 0) {
                            break;
                        }
                        depth--;
                    }
                }
                // A value right after '/' is a path segment; anything else (query(...), a prepared ?a=b) is the query.
                if (!out.isEmpty() && out.charAt(out.length() - 1) == '/') {
                    out.append('p');
                }
                i = j + 1;
            }
            else {
                out.append(literal.charAt(i++));
            }
        }
        String path = out.toString();
        int q = path.indexOf('?');
        return q < 0 ? path : path.substring(0, q);
    }

    @Test
    void templatePathsAreReducedToRoutablePaths()
    {
        assertEquals("/api/v1/resource-groups/p/effective", path("/api/v1/resource-groups/${enc(rgName)}/effective${query({ account })}"));
        assertEquals("/api/v1/guard-rules", path("/api/v1/guard-rules${query({ dataSource: r.dataSource, workload: r.workload })}"));
        assertEquals("/api/v1/quota-overrides", path("/api/v1/quota-overrides?includeExpired=${showExpired ? 'true' : 'false'}"));
        assertEquals("/api/v1/trino-backends/p/p", path("/api/v1/trino-backends/${enc(b.name)}/${active ? 'activate' : 'deactivate'}"));
        assertEquals("/api/v1/usage", path("/api/v1/usage${qs}"));
    }

    @Test
    void everyUiCallReachesASessionRouteOfTheApi()
            throws Exception
    {
        List<Call> calls = uiCalls();
        assertTrue(calls.size() > 40, "the scan found the UI's calls: " + calls.size());
        JavalinTest.test(console(), (_, client) -> {
            List<String> broken = new ArrayList<>();
            for (Call call : calls) {
                // Trino backends: activate/deactivate is one path segment chosen at run time; check both.
                List<String> paths = call.path().endsWith("/p/p") && call.path().startsWith("/api/v1/trino-backends/")
                        ? List.of(call.path().replace("/p/p", "/p/activate"), call.path().replace("/p/p", "/p/deactivate"))
                        : List.of(call.path());
                for (String path : paths) {
                    HttpResponse<String> answer = send(client.getOrigin(), call.method(), path);
                    JsonNode body = Json.tryParse(answer.body());
                    String code = body == null ? "" : body.path("code").asText("");
                    if (answer.statusCode() == 404 || answer.statusCode() == 405) {
                        broken.add(call.file() + ": " + call.method() + " " + path + " has no route (" + answer.statusCode() + " " + code + ")");
                    }
                    else if ("UNAUTHORIZED".equals(code) || "WRONG_TOKEN_SCOPE".equals(code)) {
                        broken.add(call.file() + ": " + call.method() + " " + path + " is an internal endpoint");
                    }
                }
            }
            assertTrue(broken.isEmpty(), String.join("\n", broken));
        });
    }

    @Test
    void theUiAndItsShortcutsAreServed()
    {
        JavalinTest.test(console(), (_, client) -> {
            for (String shortcut : List.of("/", "/index.html", "/ui")) {
                HttpResponse<String> redirect = send(client.getOrigin(), "GET", shortcut);
                assertEquals(302, redirect.statusCode(), shortcut);
                assertEquals("/ui/", redirect.headers().firstValue("Location").orElse(""), shortcut);
            }
            HttpResponse<String> index = send(client.getOrigin(), "GET", "/ui/");
            assertEquals(200, index.statusCode());
            assertTrue(index.body().contains("<script type=\"module\"") && index.body().contains("/ui/assets/"), index.body());
            assertEquals(200, send(client.getOrigin(), "GET", "/healthz").statusCode());
            // An anonymous caller reaches neither the API nor the internal endpoints.
            assertEquals("LOGIN_REQUIRED", Json.tryParse(send(client.getOrigin(), "GET", "/api/v1/tenants").body()).path("code").asText());
            assertEquals("UNAUTHORIZED", Json.tryParse(send(client.getOrigin(), "GET", "/internal/v1/workspace/identity/alice").body()).path("code").asText());
            assertEquals("NOT_FOUND", Json.tryParse(send(client.getOrigin(), "GET", "/internal/v1/serving/snapshot").body()).path("code").asText());
        });
    }

    @Test
    void theScanCoversEveryPageTheAppRoutesTo()
            throws Exception
    {
        Path src = uiSourceRoot();
        Path entry = governanceEntry(src);
        List<Path> modules = uiModules(src);
        Matcher page = Pattern.compile("import\\('(\\.\\./governance/pages/[^']+|\\./pages/[^']+)'\\)").matcher(Files.readString(entry, StandardCharsets.UTF_8));
        int pages = 0;
        while (page.find()) {
            pages++;
            Path target = resolveModule(entry, page.group(1));
            assertTrue(modules.contains(target), page.group(1) + " is routed but not scanned");
        }
        assertTrue(pages >= 18, "the console's pages are routed from " + entry.getFileName() + ": " + pages);
        Path formFields = Files.isDirectory(src.resolve("governance"))
                ? src.resolve("governance/components/FormFields.tsx").normalize()
                : src.resolve("components/FormFields.tsx").normalize();
        assertTrue(modules.contains(formFields), "modules the pages import are scanned too");
    }

    @Test
    void theUiBuildsNoHtmlFromStrings()
            throws Exception
    {
        Path src = uiSourceRoot();
        try (Stream<Path> files = Files.walk(src)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".ts") || f.toString().endsWith(".tsx")).toList()) {
                String code = Files.readString(file, StandardCharsets.UTF_8);
                assertTrue(!code.contains(".innerHTML") && !code.contains(".outerHTML") && !code.contains("insertAdjacentHTML(")
                                && !code.contains("dangerouslySetInnerHTML"),
                        file + " must build the UI with React JSX / text nodes only");
            }
        }
    }
}
