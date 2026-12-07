package io.uqp.console.http;

import io.javalin.Javalin;
import io.javalin.testtools.JavalinTest;
import io.uqp.console.auth.AccessGuard;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.auth.InternalTokens;
import io.uqp.console.auth.SessionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The UI from the classpath folder {@code ui/} under {@code /ui/}, open to anyone, never anything outside that folder.
 */
class StaticFilesTest
{
    @TempDir
    static Path tokens;

    private static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    /** The console's web server with no routes, behind the real access check, for an anonymous caller. */
    private static Javalin ui()
    {
        SessionService sessions = new SessionService(() -> new byte[32], Set.of(), Clock.systemUTC());
        AccessGuard guard = new AccessGuard(sessions, new InternalTokens(tokens, Clock.systemUTC()), a -> new ConsoleUser(a, false, Set.of()));
        return WebServer.create(guard::check, _ -> {}, _ -> {});
    }

    private static HttpResponse<String> get(String origin, String path)
            throws Exception
    {
        return CLIENT.send(HttpRequest.newBuilder(URI.create(origin + path)).build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    void servesTheUiWithTypeNoCacheAndNoFraming()
    {
        JavalinTest.test(ui(), (_, client) -> {
            HttpResponse<String> index = get(client.getOrigin(), "/ui/");
            assertEquals(200, index.statusCode());
            assertEquals(Files.readString(Path.of(StaticFilesTest.class.getClassLoader().getResource("ui/index.html").toURI()), StandardCharsets.UTF_8), index.body());
            assertEquals("text/html;charset=utf-8", index.headers().firstValue("Content-Type").orElse("").replace(" ", "").toLowerCase(Locale.ROOT));
            assertEquals("no-cache", index.headers().firstValue("Cache-Control").orElse(""));
            assertEquals("DENY", index.headers().firstValue("X-Frame-Options").orElse(""));
            assertEquals("nosniff", index.headers().firstValue("X-Content-Type-Options").orElse(""));

            Matcher scripts = Pattern.compile("<script[^>]+src=\"(/ui/assets/[^\"]+\\.js)\"").matcher(index.body());
            List<String> jsPaths = new ArrayList<>();
            while (scripts.find()) {
                jsPaths.add(scripts.group(1));
            }
            assertTrue(!jsPaths.isEmpty(), "index.html should reference at least one built JS bundle");
            for (String js : jsPaths) {
                HttpResponse<String> r = get(client.getOrigin(), js);
                assertEquals(200, r.statusCode(), js);
                assertEquals("text/javascript;charset=utf-8", r.headers().firstValue("Content-Type").orElse("").replace(" ", "").toLowerCase(Locale.ROOT), js);
                assertEquals("no-cache", r.headers().firstValue("Cache-Control").orElse(""), js);
            }

            Matcher styles = Pattern.compile("<link[^>]+href=\"(/ui/assets/[^\"]+\\.css)\"").matcher(index.body());
            List<String> cssPaths = new ArrayList<>();
            while (styles.find()) {
                cssPaths.add(styles.group(1));
            }
            assertTrue(!cssPaths.isEmpty(), "index.html should reference at least one built CSS bundle");
            for (String css : cssPaths) {
                HttpResponse<String> r = get(client.getOrigin(), css);
                assertEquals(200, r.statusCode(), css);
                assertEquals("text/css;charset=utf-8", r.headers().firstValue("Content-Type").orElse("").replace(" ", "").toLowerCase(Locale.ROOT), css);
                assertEquals("no-cache", r.headers().firstValue("Cache-Control").orElse(""), css);
            }
        });
    }

    @Test
    void aMissingFileIsAJson404()
    {
        JavalinTest.test(ui(), (_, client) -> {
            for (String path : List.of("/ui/nope.js", "/ui/pages/", "/ui/README")) {
                HttpResponse<String> r = get(client.getOrigin(), path);
                assertEquals(404, r.statusCode(), path);
                assertEquals("NOT_FOUND", Json.tryParse(r.body()).get("code").asText(), path);
                assertEquals("没有这个页面文件", Json.tryParse(r.body()).get("message").asText(), path);
            }
        });
    }

    @Test
    void nothingOutsideTheUiFolderIsServed()
    {
        // The console's own classes sit next to ui/ on the classpath: none of these may reach them.
        List<String> attempts = List.of(
                "/ui/../io/uqp/console/ConsoleApp.class",
                "/ui/pages/../../io/uqp/console/ConsoleApp.class",
                "/ui/%2e%2e/io/uqp/console/ConsoleApp.class",
                "/ui/%2E%2E/io/uqp/console/ConsoleApp.class",
                "/ui/..%2Fio%2Fuqp%2Fconsole%2FConsoleApp.class",
                "/ui/pages%2F..%2F..%2Fio/uqp/console/ConsoleApp.class",
                "/ui/..%5Cio%5Cuqp%5Cconsole%5CConsoleApp.class",
                "/ui/..\\io\\uqp\\console\\ConsoleApp.class",
                "/ui//io/uqp/console/ConsoleApp.class",
                "/ui/app.js%00.html",
                "/ui/C:ConsoleApp.class",
                "/io/uqp/console/ConsoleApp.class",
                "/uix/app.js");
        JavalinTest.test(ui(), (server, _) -> {
            for (String path : attempts) {
                String answer = raw(server.port(), "GET " + path + " HTTP/1.1");
                assertTrue(answer.startsWith("HTTP/1.1 4"), path + " -> " + answer.lines().findFirst().orElse(""));
                assertNotEquals(-1, answer.indexOf("\r\n\r\n"), path);
                assertTrue(!answer.contains("ConsoleApp") || !answer.contains("SourceFile"), path + " served a class file");
            }
        });
    }

    /** One request over a plain socket, so odd paths reach the server exactly as written. */
    private static String raw(int port, String requestLine)
            throws Exception
    {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            OutputStream out = socket.getOutputStream();
            out.write((requestLine + "\r\nHost: localhost\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            try (InputStream in = socket.getInputStream()) {
                return new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
            }
        }
    }
}
