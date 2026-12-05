package io.uqp.adapter;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static io.uqp.adapter.TestAdapter.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueryOwnerTest
{
    @TempDir Path temp;

    private TestAdapter adapter(String directory) throws Exception
    {
        return new TestAdapter(Files.createDirectory(temp.resolve(directory)), TestAdapter.defaults());
    }

    @Test
    void queryIdEmbedsBootIdAndGroupSlugAndValidatesSlug() throws Exception
    {
        try (TestAdapter t = adapter("current")) {
            CountDownLatch finish = new CountDownLatch(1);
            t.driver.on("hold", (request, sink) -> {
                assertTrue(finish.await(30, TimeUnit.SECONDS));
                FakeDriver.rows(1).run(request, sink);
            });
            Map<String, Object> first = json(t.submit("hold", Map.of("X-Trino-Session", "uqp_sync_wait_ms=0")).body());
            String id = (String) first.get("id");
            String next = (String) first.get("nextUri");
            String boot = (String) json(t.call("GET", "/livez").body()).get("bootId");
            assertTrue(id.matches("[0-9]{8}_[0-9]{6}_[0-9]{5}_uqpa" + boot + "[0-9a-f]{32}zdbag1z"));
            assertEquals(boot, json(t.call("GET", "/readyz").body()).get("bootId"));
            assertEquals(404, t.call("HEAD", next.replaceFirst("/x[0-9a-f]{32}/", "/x" + "0".repeat(32) + "/")).statusCode());
            finish.countDown();
            List<Map<String, Object>> pages = t.follow(first);
            String lastUri = (String) pages.get(pages.size() - 2).get("nextUri");
            assertEquals(pages.getLast().get("data"), json(t.call("GET", lastUri).body()).get("data"));
            TestAdapter.await(() -> t.adapter.inFlight() == 0, "engine permit released");
            t.adapter.reap(System.currentTimeMillis() + 100_000);
            assertEquals(404, t.call("GET", lastUri).statusCode());
        }
    }

    @Test
    void previousPodCannotBePagedOrCancelledOnReplacement() throws Exception
    {
        String path;
        Map<String, Object> probe;
        try (TestAdapter original = adapter("original")) {
            original.driver.on("held", FakeDriver.untilCancelled(0));
            Map<String, Object> page = json(original.submit("held", Map.of("X-Trino-Session", "uqp_sync_wait_ms=0")).body());
            path = URI.create((String) page.get("nextUri")).getPath();
            probe = json(original.call("GET", "/livez").body());
            assertEquals("db-analytic-g1", probe.get("group"));
            assertEquals("dbag1", probe.get("slug"));
            assertEquals(probe.get("bootId"), json(original.call("GET", "/readyz").body()).get("bootId"));
            assertEquals(204, original.call("DELETE", path).statusCode());
            original.adapter.drain();
            assertEquals(503, original.call("GET", "/readyz").statusCode());
            assertEquals(probe, json(original.call("GET", "/livez").body()));
        }
        try (TestAdapter replacement = adapter("replacement")) {
            assertNotEquals(probe.get("bootId"), json(replacement.call("GET", "/livez").body()).get("bootId"));
            for (String method : List.of("GET", "HEAD", "DELETE")) {
                assertEquals(410, replacement.call(method, path).statusCode());
            }
            assertEquals("ADAPTER_OWNER_GONE", json(replacement.call("GET", path).body()).get("code"));
            assertEquals(404, replacement.call("GET", path.replace("zdbag1z", "zotherz")).statusCode());
            assertEquals(404, replacement.call("GET", path.replaceFirst("/x[a-f0-9]{32}/", "/malformed/")).statusCode());
            assertTrue(replacement.driver.requests.isEmpty());
        }
    }

    @Test
    void drainDuringCredentialRefreshCannotLaunchSql() throws Exception
    {
        var refresh = new CountDownLatch(1);
        var resume = new CompletableFuture<Void>();
        var lookups = new AtomicInteger();
        try (TestAdapter t = new TestAdapter(temp, TestAdapter.defaults(), null, null, null,
                UsageReceiptPublisher.disabled(), cid -> {
                    if (lookups.incrementAndGet() == 2) {
                        refresh.countDown();
                        resume.orTimeout(15, TimeUnit.SECONDS).join();
                    }
                    return new ConnectionCache.ConnectionSpec(cid, "analytic", "MYSQL", "jdbc:fake", "", "u", "p", 1);
                });
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var submit = executor.submit(() -> t.submit("must not run"));
            try {
                assertTrue(refresh.await(10, TimeUnit.SECONDS));
                t.adapter.drain();
            }
            finally {
                resume.complete(null);
            }
            var response = submit.get(10, TimeUnit.SECONDS);
            assertEquals(503, response.statusCode());
            assertEquals("ADAPTER_DRAINING", json(response.body()).get("code"));
            assertEquals(0, t.adapter.inFlight());
            assertTrue(t.driver.requests.isEmpty());
        }
    }

    @Test
    void preDrainGraceKeepsAcceptingSubmitsWhileReadyzIs503ThenStopsAdmission() throws Exception
    {
        AdapterServer.Settings settings = TestAdapter.settings("analytic", "DB", 4, 200, 60_000, 2_000, 64L << 20, 400L);
        try (TestAdapter t = new TestAdapter(Files.createDirectory(temp.resolve("grace")), settings)) {
            t.driver.on("during-grace", FakeDriver.rows(1));
            Thread drainer = Thread.ofVirtual().start(t.adapter::drain);
            TestAdapter.await(() -> {
                try {
                    return t.call("GET", "/readyz").statusCode() == 503;
                }
                catch (Exception e) {
                    return false;
                }
            }, "readyz answers 503");
            assertEquals(200, t.call("GET", "/livez").statusCode());

            // In-flight submit arriving during the grace window is still admitted cleanly.
            var admitted = t.submit("during-grace");
            assertEquals(200, admitted.statusCode());
            List<Map<String, Object>> pages = t.follow(json(admitted.body()));
            assertEquals(1, pages.stream().mapToInt(p -> TestAdapter.rows(p).size()).sum());

            // Once the grace window expires, drain finishes and rejects subsequent submits.
            drainer.join(5_000);
            assertFalse(drainer.isAlive());
            var refused = t.submit("after-grace");
            assertEquals(503, refused.statusCode());
            assertEquals("ADAPTER_DRAINING", json(refused.body()).get("code"));
        }
    }
}
