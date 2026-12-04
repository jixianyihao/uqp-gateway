package io.uqp.adapter;

import com.github.fppt.jedismock.RedisServer;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import redis.clients.jedis.JedisPooled;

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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueryOwnerTest
{
    @TempDir Path temp;
    private RedisServer server;
    private JedisPooled redis;
    private String redisUri;

    @BeforeEach
    void start() throws Exception
    {
        server = RedisServer.newRedisServer().start();
        redisUri = "redis://127.0.0.1:" + server.getBindPort();
        redis = new JedisPooled(new GenericObjectPoolConfig<>(), URI.create(redisUri), 15_000);
        // jedis-mock initializes its Java Lua runtime on first EVAL. Keep that fixture cost out of Adapter deadlines.
        redis.eval("return 1");
    }

    @AfterEach
    void stop() throws Exception
    {
        redis.close();
        if (server != null) {
            server.stop();
        }
    }

    private TestAdapter adapter(String directory) throws Exception
    {
        return new TestAdapter(Files.createDirectory(temp.resolve(directory)), TestAdapter.defaults(), null, null, null,
                UsageReceiptPublisher.disabled(), null, new QueryOwnerStore(redisUri));
    }

    @Test
    void claimIsExclusiveAndRenewalCannotReplaceAnotherOwner()
    {
        try (QueryOwnerStore store = new QueryOwnerStore(redisUri)) {
            assertTrue(store.claim("query", "first"));
            assertFalse(store.claim("query", "second"));
            store.renew(List.of("query"), "second");
            assertEquals("first", redis.get(QueryOwnerStore.KEY_PREFIX + "query"));
            assertTrue(redis.ttl(QueryOwnerStore.KEY_PREFIX + "query") > 0);
        }
    }

    @Test
    void renewsLiveAndRetryableResultsAndStopsAfterEviction() throws Exception
    {
        try (TestAdapter t = adapter("current")) {
            CountDownLatch finish = new CountDownLatch(1);
            t.driver.on("hold", (request, sink) -> {
                assertTrue(finish.await(30, TimeUnit.SECONDS));
                FakeDriver.rows(1).run(request, sink);
            });
            Map<String, Object> first = json(t.submit("hold", Map.of("X-Trino-Session", "uqp_sync_wait_ms=0")).body());
            String id = (String) first.get("id");
            String key = QueryOwnerStore.KEY_PREFIX + id;
            String next = (String) first.get("nextUri");
            String boot = (String) json(t.call("GET", "/livez").body()).get("bootId");
            assertTrue(id.matches("[0-9]{8}_[0-9]{6}_[0-9]{5}_uqpa" + boot + "[0-9a-f]{32}zdbag1z"));
            assertEquals(boot, redis.get(key));
            assertEquals(404, t.call("HEAD", next.replaceFirst("/x[0-9a-f]{32}/", "/x" + "0".repeat(32) + "/")).statusCode());
            redis.del(key);
            t.adapter.renewOwners();
            assertEquals(boot, redis.get(key));
            finish.countDown();
            List<Map<String, Object>> pages = t.follow(first);
            String lastUri = (String) pages.get(pages.size() - 2).get("nextUri");
            redis.del(key);
            t.adapter.renewOwners();
            assertEquals(boot, redis.get(key), "the terminal page is still retryable");
            assertEquals(pages.getLast().get("data"), json(t.call("GET", lastUri).body()).get("data"));
            TestAdapter.await(() -> t.adapter.inFlight() == 0, "engine permit released");
            t.adapter.reap(System.currentTimeMillis() + 100_000);
            redis.del(key);
            t.adapter.renewOwners();
            assertNull(redis.get(key), "no owner mapping is recreated for an evicted session");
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
    void drainDuringRegistrationCannotLaunchSql() throws Exception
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
                }, new QueryOwnerStore(redisUri));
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
    void redisLossRejectsOnlyNewWorkAndReturnsItsPermit() throws Exception
    {
        try (TestAdapter t = adapter("redis-loss")) {
            t.driver.on("held", FakeDriver.untilCancelled(0));
            Map<String, Object> first = json(t.submit("held", Map.of("X-Trino-Session", "uqp_sync_wait_ms=0")).body());
            String next = (String) first.get("nextUri");
            server.stop();
            server = null;
            var rejected = t.submit("must not run");
            assertEquals(503, rejected.statusCode());
            assertEquals("ADAPTER_OWNER_UNAVAILABLE", json(rejected.body()).get("code"));
            assertEquals(1, t.adapter.inFlight());
            assertEquals(200, t.call("HEAD", next).statusCode());
            assertEquals(200, t.call("GET", next).statusCode());
            assertEquals(204, t.call("DELETE", next).statusCode());
            assertEquals(List.of("held"), t.driver.requests.stream().map(QueryEngineDriver.ExecutionRequest::sql).toList());
        }
    }
}
