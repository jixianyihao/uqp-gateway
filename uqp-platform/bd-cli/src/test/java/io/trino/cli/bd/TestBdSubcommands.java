package io.trino.cli.bd;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.trino.cli.Console;
import io.trino.cli.QueryRunner;
import io.trino.cli.TableNameCompleter;
import io.trino.cli.Theme;
import io.trino.cli.Trino;
import io.trino.client.ClientSession;
import io.trino.client.uri.TrinoUri;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

/** catalogs, history (top, export, import), save, run, rerun and the REPL commands. */
class TestBdSubcommands
{
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TRINO_CATALOGS = """
            [{"cid":"48","catalog":"mysql","engine":"TRINO"},{"cid":"10","catalog":"tpch","engine":"TRINO"}]
            """;
    private static final String WORKSPACE_QUERY = """
            {"id":"qry-0123456789ab","name":"日报","owner":"alice","tenantId":"a","source":"bd-cli",
             "cid":"10","catalog":"memory","schema":"tiny","sql":"SELECT 88","versions":[{"sql":"SELECT 77"}]}
            """;

    @TempDir
    Path temp;

    private FakeGateway gateway;
    private Map<String, String> env;
    private String userHome;

    @BeforeEach
    void start()
            throws Exception
    {
        gateway = new FakeGateway();
        env = new HashMap<>();
        env.put(BdEnv.SERVER, gateway.url());
        env.put(BdEnv.TOKEN, "person-alice");
        env.put(BdEnv.HOME, temp.resolve("home").toString());
        env.put(BdEnv.CA_FILE, TestCerts.rotationBundle().toString());
        userHome = System.getProperty("user.home");
        System.setProperty("user.home", temp.resolve("user").toString());
    }

    @AfterEach
    void stop()
    {
        gateway.close();
        System.setProperty("user.home", userHome);
        BdEnv.override(null);
        BdCli.reset();
    }

    private CliRun run(String... args)
    {
        return CliRun.run(env, args);
    }

    private BdHistoryStore store()
            throws Exception
    {
        return BdHistoryStore.open(temp.resolve("home").resolve("history.db"));
    }

    @Test
    void workspaceSaveUsesTheExplicitOriginAndOnlyReturnsMetadata()
            throws Exception
    {
        try (FakeGateway workspace = new FakeGateway()) {
            env.put(BdEnv.WORKSPACE_URL, workspace.url() + "/");
            workspace.workspaceQuery = WORKSPACE_QUERY;
            workspace.workspaceStatus = 201;
            Path config = temp.resolve("config");
            Files.writeString(config, "access-token=from-config\n");
            env.put(BdEnv.CONFIG, config.toString());
            CliRun save = run("save", "日报", "--sql", "SELECT 88;", "--catalog", "memory", "--schema", "tiny",
                    "--desc", "每日统计", "--tags", "one, two", "--request-id", "abc-1", "--agent");
            assertThat(save.code).as(save.toString()).isZero();
            assertThat(save.lines()).hasSize(1);
            JsonNode result = MAPPER.readTree(save.stdout);
            assertThat(result.path("url").asText()).isEqualTo(workspace.url() + "/#/queries?id=qry-0123456789ab");
            assertThat(result.path("target").asText()).isEqualTo("workspace");
            assertThat(result.path("owner").asText()).isEqualTo("alice");
            assertThat(save.stdout + save.stderr).doesNotContain("SELECT", "versions", "from-config", "person-alice");
            FakeGateway.Call call = workspace.submitted();
            assertThat(call.path()).isEqualTo("/ws/api/v1/cli/queries");
            assertThat(call.headers()).containsEntry("authorization", "Bearer from-config").containsEntry("idempotency-key", "abc-1");
            assertThat(MAPPER.readTree(call.body())).isEqualTo(MAPPER.readTree("""
                    {"name":"日报","sql":"SELECT 88","catalog":"memory","schema":"tiny","description":"每日统计","tags":["one","two"]}
                    """));
            workspace.workspaceStatus = 200;
            assertThat(run("save", "日报", "--workspace", "--sql", "SELECT 88", "--cid", "c10").code).isZero();
            assertThat(MAPPER.readTree(workspace.calls.getLast().body()).path("cid").asText()).isEqualTo("10");
            assertThat(workspace.calls.getLast().headers()).doesNotContainKey("idempotency-key");
            assertThat(gateway.calls).isEmpty();
            assertThat(temp.resolve("home/history.db")).doesNotExist();
        }
    }

    @Test
    void workspaceSaveFromHistoryPreservesCatalogAndDoesNotWriteABookmark()
            throws Exception
    {
        env.put(BdEnv.WORKSPACE_URL, gateway.url());
        gateway.workspaceQuery = WORKSPACE_QUERY;
        assertThat(run("catalogs").code).isZero();
        assertThat(run("--agent", "--catalog", "memory", "--schema", "tiny", "--execute", "SELECT 88").code).isZero();
        String id;
        try (BdHistoryStore store = store()) {
            id = store.latest().orElseThrow().id.toString();
        }
        gateway.calls.clear();
        CliRun save = run("save", "日报", "--from", id, "--agent");
        assertThat(save.code).as(save.toString()).isZero();
        JsonNode body = MAPPER.readTree(gateway.submitted().body());
        assertThat(body.path("cid").asText()).isEqualTo("10");
        assertThat(body.path("catalog").asText()).isEqualTo("memory");
        assertThat(body.path("schema").asText()).isEqualTo("tiny");
        assertThat(body.path("sql").asText()).isEqualTo("SELECT 88");
        try (BdHistoryStore store = store()) {
            assertThat(store.savedQueries()).isEmpty();
        }
    }

    @Test
    void workspaceListAndGetOnlyExposeSqlOnExplicitRequest()
            throws Exception
    {
        env.put(BdEnv.WORKSPACE_URL, gateway.url());
        gateway.workspaceQuery = WORKSPACE_QUERY;
        gateway.workspaceList = "{\"queries\":[" + WORKSPACE_QUERY + "]}";
        CliRun list = run("workspace", "list", "--agent");
        assertThat(list.code).as(list.toString()).isZero();
        assertThat(MAPPER.readTree(list.stdout).path("queries").get(0).path("id").asText()).isEqualTo("qry-0123456789ab");
        assertThat(list.stdout).doesNotContain("SELECT", "versions");
        CliRun get = run("workspace", "get", "qry-0123456789ab");
        assertThat(get.code).as(get.toString()).isZero();
        assertThat(get.stdout).contains("日报").doesNotContain("SELECT", "versions");
        CliRun inspect = run("workspace", "get", "qry-0123456789ab", "--sql", "--agent");
        assertThat(MAPPER.readTree(inspect.stdout).path("sql").asText()).isEqualTo("SELECT 88");
        assertThat(inspect.stdout).doesNotContain("SELECT 77", "versions");
        assertThat(gateway.calls("POST")).isEmpty();
        assertThat(gateway.calls("GET")).allSatisfy(c -> assertThat(c.headers()).containsEntry("authorization", "Bearer person-alice"));
    }

    @Test
    void workspaceRunLoadsLatestDefinitionAndForcesReadOnlyOnTheGateway()
            throws Exception
    {
        try (FakeGateway workspace = new FakeGateway()) {
            env.put(BdEnv.WORKSPACE_URL, workspace.url());
            workspace.workspaceList = "{\"queries\":[" + WORKSPACE_QUERY + "]}";
            workspace.workspaceQuery = WORKSPACE_QUERY.replace("SELECT 88", "SELECT 99");
            CliRun byName = run("run", "日报");
            assertThat(byName.code).as(byName.toString()).isZero();
            assertThat(gateway.submitted().body()).isEqualTo("SELECT 99");
            assertThat(gateway.submitted().headers()).containsEntry("x-uqp-read-only", "true")
                    .containsEntry("x-uqp-data-source", "10").containsEntry("x-trino-catalog", "memory")
                    .containsEntry("x-trino-schema", "tiny");
            assertThat(workspace.calls).extracting(FakeGateway.Call::path)
                    .containsExactly("/ws/api/v1/cli/queries", "/ws/api/v1/cli/queries/qry-0123456789ab");
            workspace.workspaceList = "{\"queries\":[" + WORKSPACE_QUERY + "," + WORKSPACE_QUERY.replace("0123456789ab", "ffffffffffff") + "]}";
            assertThat(run("run", "日报", "--agent").stderr).contains("同名");
            assertThat(gateway.calls("POST")).hasSize(1);
            CliRun byId = run("run", "qry-0123456789ab", "--agent");
            assertThat(byId.code).as(byId.toString()).isZero();
            assertThat(gateway.calls("POST").getLast().headers()).containsEntry("x-uqp-read-only", "true")
                    .containsEntry("x-trino-source", "bd-cli-agent");
            assertThat(workspace.calls("POST")).isEmpty();
            try (BdHistoryStore store = store()) {
                assertThat(store.savedQueries()).isEmpty();
            }
        }
    }

    @Test
    void workspaceRunBindsValuesAndRejectsTargetOverridesBeforeSubmitting()
            throws Exception
    {
        env.put(BdEnv.WORKSPACE_URL, gateway.url());
        String id = "qry-0123456789ab";
        gateway.workspaceQuery = WORKSPACE_QUERY.replace("SELECT 88", "SELECT 5-${n}, '${region}'");
        CliRun ok = run("run", id, "--agent", "--var", "n=-2", "--var", "region=O'Reilly");
        assertThat(ok.code).as(ok.toString()).isZero();
        assertThat(gateway.submitted().body()).isEqualTo("SELECT 5- -2 , 'O''Reilly'");
        assertThat(gateway.submitted().headers()).containsEntry("x-uqp-data-source", "10")
                .containsEntry("x-trino-catalog", "memory").containsEntry("x-uqp-read-only", "true");
        assertThat(run("run", id, "--var", "n=text", "--var", "region=a").code).isNotZero();
        assertThat(run("run", id, "--var", "n=2").code).isNotZero();
        gateway.workspaceQuery = WORKSPACE_QUERY;
        assertThat(run("run", id, "--var", "unused=x").code).isNotZero();
        for (String option : new String[] {"--cid=11", "--catalog=tpch", "--schema=other",
                "--extra-header=x-uqp-DATA-source=11", "--extra-header=X-TRINO-CATALOG=tpch", "--extra-header=X-Trino-Schema=other"}) {
            CliRun blocked = run("run", id, "--agent", option);
            assertThat(blocked.code).as(option).isNotZero();
            // The upstream Trino converter already rejects protocol headers before our target guard runs.
            assertThat(blocked.stderr).as(option + ": " + blocked).containsAnyOf("不能覆盖", "cannot be set as an extra header");
        }
        gateway.workspaceQuery = WORKSPACE_QUERY.replace("\"cid\":\"10\",", "");
        assertThat(run("run", id).stderr).contains("缺少");
        gateway.workspaceQuery = WORKSPACE_QUERY.replace("\"catalog\":\"memory\",", "");
        assertThat(run("run", id).stderr).contains("缺少");
        gateway.workspaceQuery = WORKSPACE_QUERY.replace("\"cid\":", "\"engine\":\"SPARK\",\"cid\":");
        assertThat(run("run", id).stderr).contains("SPARK", "TRINO");
        assertThat(gateway.calls("POST")).hasSize(1);
    }

    @Test
    void workspaceAcceptsNamesWithQueryPrefixAndAnEmptySchema()
            throws Exception
    {
        env.put(BdEnv.WORKSPACE_URL, gateway.url());
        gateway.workspaceQuery = WORKSPACE_QUERY.replace("日报", "qry-daily").replace("tiny", "");
        gateway.workspaceList = "{\"queries\":[" + gateway.workspaceQuery + "]}";
        CliRun result = run("run", "qry-daily", "--agent");
        assertThat(result.code).as(result.toString()).isZero();
        assertThat(gateway.submitted().headers()).doesNotContainKey("x-trino-schema")
                .containsEntry("x-trino-catalog", "memory").containsEntry("x-uqp-read-only", "true");
    }

    @Test
    void workspaceFailuresNeverBecomeLocalSavesOrLocalRuns()
            throws Exception
    {
        assertThat(run("save", "local", "--agent", "--sql", "SELECT 1").stdout).contains("\"target\":\"local\"");
        assertThat(run("save", "explicit", "--workspace", "--sql", "SELECT 1", "--cid", "10").code).isNotZero();
        assertThat(run("run", "local", "--workspace").code).isNotZero();
        env.put(BdEnv.WORKSPACE_URL, gateway.url());
        assertThat(run("save", "both", "--workspace", "--local", "--sql", "SELECT 1").code).isEqualTo(2);
        assertThat(run("save", "missing", "--sql", "SELECT 1").code).isNotZero();
        assertThat(run("save", "invalid", "--sql", "SELECT 1", "--cid", "10", "--request-id", "bad key").code).isNotZero();
        assertThat(run("save", "keep", "--local", "--sql", "SELECT 2").code).isZero();
        assertThat(run("run", "keep", "--local", "--dry-run").stdout).contains("SELECT 2");
        assertThat(gateway.calls).isEmpty();
        gateway.workspaceQuery = "SELECT 42 person-alice";
        for (int status : new int[] {401, 403, 409, 503}) {
            gateway.workspaceStatus = status;
            CliRun save = run("save", "remote", "--agent", "--sql", "SELECT 42", "--cid", "10");
            assertThat(save.code).isNotZero();
            assertThat(save.stdout).isEmpty();
            assertThat(save.stderr).contains("HTTP " + status).doesNotContain("SELECT 42", "person-alice");
        }
        assertThat(run("run", "local").code).isNotZero();
        assertThat(gateway.calls).noneMatch(c -> c.path().equals("/v1/statement"));
        try (BdHistoryStore store = store()) {
            assertThat(store.savedQueries()).extracting(q -> q.name).containsExactlyInAnyOrder("local", "keep");
        }
    }

    @Test
    void workspaceRequiresVerifiedHttpsAndNeverFollowsRedirects()
            throws Exception
    {
        for (String url : new String[] {"http://localhost", "https://user@localhost", "https://localhost/path", "https://localhost?x=token"}) {
            env.put(BdEnv.WORKSPACE_URL, url);
            CliRun result = run("workspace", "list");
            assertThat(result.code).isNotZero();
            assertThat(result.stderr).contains("BD_CLI_WORKSPACE_URL").doesNotContain("person-alice", "user@", "x=token");
        }
        env.put(BdEnv.WORKSPACE_URL, gateway.url());
        assertThat(run("workspace", "list", "--insecure").code).isNotZero();
        assertThat(gateway.calls).isEmpty();
        try (FakeGateway other = new FakeGateway()) {
            gateway.workspaceStatus = 307;
            gateway.workspaceRedirect = other.url() + "/ws/api/v1/cli/queries";
            assertThat(run("save", "test", "--sql", "SELECT 1", "--catalog", "memory").code).isNotZero();
            assertThat(run("workspace", "list").code).isNotZero();
            assertThat(gateway.calls).hasSize(2);
            assertThat(other.calls).isEmpty();
        }
        env.remove(BdEnv.TOKEN);
        assertThat(run("workspace", "list").stderr).contains("BD_CLI_TOKEN");
        assertThat(gateway.calls).hasSize(2);
    }

    @Test
    void catalogsListsTheDirectoryAsATableOrJson()
            throws Exception
    {
        CliRun table = run("catalogs");
        assertThat(table.code).as(table.toString()).isZero();
        assertThat(table.stdout).contains("tpch", "c48", "spark_default", "MYSQL", "(4 rows)");
        CliRun json = run("catalogs", "--output-format", "json");
        assertThat(json.code).isZero();
        JsonNode rows = MAPPER.readTree(json.stdout);
        assertThat(rows).hasSize(4);
        assertThat(rows.get(2).get("cid").asText()).isEqualTo("48");
        assertThat(rows.get(2).get("dialect").asText()).isEqualTo("mysql");
        assertThat(gateway.calls("GET")).allSatisfy(c -> assertThat(c.headers()).containsEntry("authorization", "Bearer person-alice"));
        // connection options go after the subcommand, like every other option
        assertThat(run("catalogs", "--access-token", "other").code).isZero();
        assertThat(gateway.calls("GET").get(2).headers()).containsEntry("authorization", "Bearer other");
        CliRun before = run("--agent", "catalogs");
        assertThat(before.code).isEqualTo(2);
        assertThat(before.stderr).contains("选项要写在子命令后面");
    }

    @Test
    void replayPreviewBookmarksAndHistoryUseTheSelectedGatewayDirectory()
            throws Exception
    {
        try (FakeGateway other = new FakeGateway()) {
            other.catalogsBody = "[{\"cid\":\"10\",\"catalog\":\"iceberg\",\"engine\":\"TRINO\"}]";
            assertThat(run("catalogs").code).isZero();
            assertThat(run("catalogs", "--server", other.url()).code).isZero();
            assertThat(run("save", "old", "--sql", "SELECT 1", "--cid", "10").code).isZero();
            assertThat(run("run", "old", "--dry-run").stderr).contains("--catalog");
            assertThat(run("run", "old", "--server", other.url(), "--dry-run").stdout).contains("catalog：iceberg");
            assertThat(run("save", "on-first", "--sql", "SELECT 1", "--catalog", "memory").code).isZero();
            env.put(BdEnv.SERVER, other.url());
            assertThat(run("save", "on-second", "--sql", "SELECT 1", "--catalog", "memory").code).isZero();
            assertThat(run("--catalog", "memory", "--execute", "SELECT 1").code).isZero();
            try (BdHistoryStore store = store()) {
                assertThat(store.saved("on-first").orElseThrow().cid).isEqualTo("10");
                assertThat(store.saved("on-second").orElseThrow().cid).isEqualTo("memory");
                assertThat(store.saved("on-second").orElseThrow().engine).isNull();
                assertThat(store.latest().orElseThrow().cid).isEqualTo("memory");
                assertThat(store.latest().orElseThrow().engine).isNull();
            }
        }
    }

    @Test
    void savedQueryRunsWithVariablesOnItsDatasourceAndSchema()
            throws Exception
    {
        CliRun saved = run("save", "daily", "--sql", "SELECT region, SUM(gmv) FROM daily_sales WHERE dt = '${dt}';", "--cid", "c48",
                "--schema", "uqp_biz", "--desc", "每日销售", "--tags", "sales,daily");
        assertThat(saved.code).as(saved.toString()).isZero();
        assertThat(saved.stdout).contains("已保存书签 daily（cid=48，schema=uqp_biz）");

        CliRun missing = run("run", "daily");
        assertThat(missing.code).isEqualTo(2);
        assertThat(missing.stderr).contains("书签里的变量没有给值：dt");
        assertThat(gateway.calls("POST")).isEmpty();

        CliRun result = run("run", "daily", "--var", "dt=2026-11-30", "--output-format", "json");
        assertThat(result.code).as(result.toString()).isZero();
        FakeGateway.Call call = gateway.submitted();
        assertThat(call.body()).isEqualTo("SELECT region, SUM(gmv) FROM daily_sales WHERE dt = '2026-11-30'");
        assertThat(call.headers()).containsEntry("x-trino-catalog", "c48").containsEntry("x-trino-schema", "uqp_biz");
        assertThat(result.lines()).hasSize(10);
        assertThat(MAPPER.readTree(result.lines().get(0)).get("id").asLong()).isEqualTo(1);
        try (BdHistoryStore store = store()) {
            assertThat(store.saved("daily").orElseThrow().useCount).isEqualTo(1);
            assertThat(store.saved("daily").orElseThrow().tags).isEqualTo("sales,daily");
        }

        CliRun dryRun = run("run", "daily", "--var", "dt=2026-12-01", "--dry-run");
        assertThat(dryRun.code).isZero();
        assertThat(dryRun.stdout).contains("数据源：48，schema：uqp_biz", "dt = '2026-12-01'");
        assertThat(gateway.calls("POST")).hasSize(1);

        CliRun unknown = run("run", "nope");
        assertThat(unknown.code).isEqualTo(2);
        assertThat(unknown.stderr).contains("找不到书签：nope");
    }

    @Test
    void migratingLegacyBookmarksKeepsBothTiedWritesAndReplaysTheCorrectTarget()
            throws Exception
    {
        assertThat(run("save", "sales", "--sql", "SELECT 1", "--catalog", "memory", "--schema", "tiny").code).isZero();
        assertThat(run("run", "sales").code).isZero();
        long updated;
        try (BdHistoryStore store = store()) {
            updated = store.saved("sales").orElseThrow().updatedAt;
        }
        String prefix = "sales-legacy-" + updated;
        assertThat(run("save", prefix, "--sql", "SELECT 3").code).isZero();
        Path database = temp.resolve("home").resolve("history.db");
        String createLegacy = "CREATE TABLE bookmarks(name TEXT PRIMARY KEY, cid TEXT NOT NULL, sql_text TEXT NOT NULL, description TEXT NOT NULL, updated_at INTEGER NOT NULL)";
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database); Statement st = connection.createStatement()) {
            st.execute(createLegacy);
            st.execute("INSERT INTO bookmarks VALUES('sales','48','SELECT 2',''," + updated + "),"
                    + "('" + prefix + "-2','48','SELECT 4',''," + updated + ")");
        }
        CliRun original = run("run", "sales", "--dry-run");
        assertThat(original.code).isZero();
        assertThat(original.stdout).contains("SELECT 1", "memory", "tiny");
        assertThat(original.stderr).contains(prefix + "-3");
        assertThat(run("run", prefix + "-3").code).isZero();
        assertThat(gateway.calls("POST").get(1).headers()).containsEntry("x-trino-catalog", "c48");
        assertThat(gateway.calls("POST").get(1).body()).isEqualTo("SELECT 2");
        // Reopening the old CLI can recreate the same source row after a successful migration.
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database); Statement st = connection.createStatement()) {
            st.execute(createLegacy);
            st.execute("INSERT INTO bookmarks VALUES('sales','48','SELECT 2',''," + updated + ")");
        }
        try (BdHistoryStore store = store()) {
            assertThat(store.savedQueries()).hasSize(4);
        }
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + database); Statement st = connection.createStatement()) {
            st.execute(createLegacy);
            st.execute("INSERT INTO bookmarks VALUES('sales','48','SELECT 5','legacy edit'," + (updated + 1) + ")");
        }
        try (BdHistoryStore store = store()) {
            BdHistoryStore.SavedQuery latest = store.saved("sales").orElseThrow();
            assertThat(latest.sql).isEqualTo("SELECT 5");
            assertThat(latest.cid).isEqualTo("48");
            assertThat(latest.catalog).isNull();
            assertThat(latest.schema).isNull();
            assertThat(latest.engine).isNull();
            assertThat(latest.useCount).isEqualTo(1);
            assertThat(latest.createdAt).isEqualTo(updated);
            assertThat(store.saved(prefix).orElseThrow().sql).isEqualTo("SELECT 3");
            assertThat(store.saved(prefix + "-2").orElseThrow().sql).isEqualTo("SELECT 4");
        }
    }

    @Test
    void historyEntryCanBeSavedAndRerunOnItsOwnDatasource()
            throws Exception
    {
        gateway.catalogsBody = TRINO_CATALOGS;
        assertThat(run("--cid", "48", "--schema", "uqp_biz", "--execute", "SELECT * FROM daily_sales").code).isZero();
        long id;
        try (BdHistoryStore store = store()) {
            id = store.latest().orElseThrow().id;
        }
        assertThat(run("save", "sales", "--from", String.valueOf(id)).code).isZero();
        assertThat(run("save", "bad", "--from", String.valueOf(id), "--cid", "10").code).isEqualTo(2);
        assertThat(run("save", "bad name", "--sql", "SELECT 1").code).isEqualTo(2);

        CliRun dryRun = run("rerun", String.valueOf(id), "--dry-run");
        assertThat(dryRun.stdout).contains("数据源：48，schema：uqp_biz", "SELECT * FROM daily_sales");

        CliRun rerun = run("rerun", String.valueOf(id), "--output-format", "TSV");
        assertThat(rerun.code).as(rerun.toString()).isZero();
        assertThat(gateway.calls("POST")).hasSize(2).allSatisfy(c -> assertThat(c.headers())
                .containsEntry("x-trino-catalog", "mysql")
                .containsEntry("x-trino-schema", "uqp_biz"));
        assertThat(rerun.lines()).hasSize(10).first().isEqualTo("1\t" + gateway.text(1));

        // an explicit target wins over the saved one
        assertThat(run("run", "sales", "--cid", "10").code).isZero();
        assertThat(gateway.calls("POST").get(2).headers()).containsEntry("x-trino-catalog", "tpch");

        assertThat(run("rerun", "999").code).isEqualTo(2);
    }

    private String recordLegacyQuery(String engine)
            throws Exception
    {
        try (BdHistoryStore store = store()) {
            BdHistoryStore.Entry entry = new BdHistoryStore.Entry();
            entry.cid = "10";
            entry.catalog = "memory";
            entry.engine = engine;
            entry.sql = "SELECT 88";
            entry.status = BdHistoryStore.SUCCEEDED;
            entry.executedAt = System.currentTimeMillis() / 1000;
            return Long.toString(store.record(entry));
        }
    }

    @Test
    void nonTrinoHistoryCanBeArchivedLocallyButNotReplayedOrSentToWorkspace()
            throws Exception
    {
        env.put(BdEnv.WORKSPACE_URL, gateway.url());
        for (String engine : new String[] {"SPARK", "MYSQL"}) {
            String id = recordLegacyQuery(engine);
            assertThat(run("save", "old", "--local", "--from", id).code).isZero();
            for (CliRun blocked : new CliRun[] {
                    run("run", "old", "--local"),
                    run("rerun", id, "--catalog", "tpch"),
                    run("save", "old", "--workspace", "--from", id)}) {
                assertThat(blocked.code).isNotZero();
                assertThat(blocked.stderr).contains(engine, "TRINO");
            }
            try (BdHistoryStore store = store()) {
                BdHistoryStore.SavedQuery saved = store.saved("old").orElseThrow();
                assertThat(saved.engine).isEqualTo(engine);
                assertThat(saved.useCount).isZero();
            }
        }
        assertThat(gateway.calls).isEmpty();
    }

    @Test
    void replRejectsNonTrinoTargetsBeforeChangingSessionOrReturningSql()
            throws Exception
    {
        String id = recordLegacyQuery("SPARK");
        BdEnv.override(env);
        Console console = new Console();
        CommandLine.ParseResult parsed = Trino.createCommandLine(console).parseArgs("--catalog", "tpch");
        BdCli.prepare(console.clientOptions, parsed);
        TrinoUri uri = console.clientOptions.getTrinoUri();
        try (QueryRunner runner = new QueryRunner(Theme.NONE, uri, console.clientOptions.toClientSession(uri), false, 100, 100)) {
            BdCli.attach(uri, runner);
            assertThat(BdRepl.handle("SAVE old " + id, runner, () -> {}).handled()).isTrue();
            for (String command : new String[] {"RUN old --catalog memory", "RERUN " + id}) {
                assertThat(capture(() -> {
                    BdRepl.Action action = BdRepl.handle(command, runner, () -> {});
                    assertThat(action.handled()).isTrue();
                    assertThat(action.statement()).isEmpty();
                })).contains("SPARK", "TRINO");
                assertThat(runner.getSession().getCatalog()).contains("tpch");
            }
        }
        assertThat(gateway.calls).isEmpty();
    }

    @Test
    void historyAndBookmarksReplayTheRecordedCatalogOnASharedDatasource()
            throws Exception
    {
        assertThat(run("catalogs").code).isZero();
        assertThat(run("--catalog", "memory", "--schema", "tiny", "--execute", "SELECT * FROM orders").code).isZero();
        String id;
        try (BdHistoryStore store = store()) {
            BdHistoryStore.Entry entry = store.latest().orElseThrow();
            assertThat(entry.cid).isEqualTo("10");
            assertThat(entry.catalog).isEqualTo("memory");
            id = entry.id.toString();
        }
        assertThat(run("save", "orders", "--from", id).code).isZero();
        assertThat(run("rerun", id).code).isZero();
        assertThat(run("run", "orders").code).isZero();
        assertThat(run("rerun", id, "--catalog", "tpch").code).isZero();
        assertThat(run("run", "orders", "--catalog=tpch").code).isZero();
        assertThat(run("save", "manual", "--sql", "SELECT * FROM orders", "--catalog", "memory", "--schema", "tiny").code).isZero();
        assertThat(run("run", "manual").code).isZero();
        assertThat(gateway.calls("POST")).extracting(call -> call.headers().get("x-trino-catalog"))
                .containsExactly("memory", "memory", "memory", "tpch", "tpch", "memory");
        assertThat(gateway.calls("POST")).allSatisfy(call -> assertThat(call.headers()).containsEntry("x-trino-schema", "tiny"));
    }

    @Test
    void legacyReplayRequiresACatalogForASharedDatasource()
            throws Exception
    {
        String id;
        try (BdHistoryStore store = store()) {
            BdHistoryStore.Entry entry = new BdHistoryStore.Entry();
            entry.cid = "10";
            entry.sql = "SELECT 1";
            entry.status = BdHistoryStore.SUCCEEDED;
            entry.executedAt = System.currentTimeMillis() / 1000;
            id = Long.toString(store.record(entry));
        }
        assertThat(run("save", "old", "--from", id).code).isZero();
        for (CliRun result : new CliRun[] {run("rerun", id), run("run", "old"), run("rerun", id, "--cid", "10")}) {
            assertThat(result.code).isNotZero();
            assertThat(result.stderr).contains("--catalog");
        }
        assertThat(gateway.calls("POST")).isEmpty();
        assertThat(run("rerun", id, "--catalog", "memory").code).isZero();
        assertThat(run("run", "old", "--catalog", "tpch").code).isZero();
        assertThat(gateway.calls("POST")).extracting(call -> call.headers().get("x-trino-catalog"))
                .containsExactly("memory", "tpch");
    }

    @Test
    void historyListsFiltersAndRanks()
            throws Exception
    {
        assertThat(run("--cid", "48", "--execute", "SELECT * FROM uqp_biz.daily_sales").code).isZero();
        assertThat(run("--cid", "48", "--execute", "SELECT * FROM uqp_biz.daily_sales").code).isZero();
        gateway.errorName = "TABLE_NOT_FOUND";
        assertThat(run("--cid", "spark_default", "--execute", "SELECT * FROM missing").code).isEqualTo(1);

        JsonNode all = MAPPER.readTree(run("history", "--output-format", "JSON").stdout);
        assertThat(all).hasSize(3);
        assertThat(all.get(0).get("status").asText()).isEqualTo("FAILED");
        assertThat(all.get(0).get("errorCode").asText()).isEqualTo("TABLE_NOT_FOUND");
        assertThat(MAPPER.readTree(run("history", "--status", "ok", "--output-format", "JSON").stdout)).hasSize(2);
        assertThat(MAPPER.readTree(run("history", "--cid", "c48", "--output-format", "JSON").stdout)).hasSize(2);
        assertThat(MAPPER.readTree(run("history", "--search", "daily_sales", "--output-format", "JSON").stdout)).hasSize(2);
        CliRun table = run("history", "--limit", "1");
        assertThat(table.stdout).contains("FAILED", "(1 row)");

        JsonNode top = MAPPER.readTree(run("history", "top", "--output-format", "JSON").stdout);
        assertThat(top.get("queries")).hasSize(1);
        assertThat(top.get("queries").get(0).get("runs").asInt()).isEqualTo(2);
        assertThat(top.get("tables").get(0).get("table").asText()).isEqualTo("uqp_biz.daily_sales");
        assertThat(run("history", "top").stdout).contains("常用 SQL", "常用表", "uqp_biz.daily_sales");
        assertThat(run("history", "--status", "maybe").code).isEqualTo(2);
        assertThat(run("history", "--limit", "0").code).isEqualTo(2);
    }

    @Test
    void exportAndImportCarryHistoryToAnotherHome()
            throws Exception
    {
        gateway.catalogsBody = TRINO_CATALOGS;
        assertThat(run("--cid", "48", "--execute", "SELECT * FROM uqp_biz.daily_sales").code).isZero();
        assertThat(run("save", "daily", "--sql", "SELECT 1", "--cid", "48").code).isZero();
        Path file = temp.resolve("history-export.json");
        CliRun exported = run("history", "export", file.toString());
        assertThat(exported.code).as(exported.toString()).isZero();

        env.put(BdEnv.HOME, temp.resolve("new-home").toString());
        CliRun imported = run("history", "import", file.toString());
        assertThat(imported.code).as(imported.toString()).isZero();
        assertThat(imported.stdout).contains("已导入 1 个书签、1 条历史");
        assertThat(MAPPER.readTree(run("history", "--output-format", "JSON").stdout)).hasSize(1);
        assertThat(run("run", "daily", "--dry-run").stdout).contains("SELECT 1");
    }

    @Test
    void replPromptAndCommands()
            throws Exception
    {
        // a REPL session as Console.run sets it up
        BdEnv.override(env);
        Console console = new Console();
        CommandLine commandLine = Trino.createCommandLine(console);
        CommandLine.ParseResult parsed = commandLine.parseArgs("--cid", "48", "--schema", "uqp_biz");
        BdCli.prepare(console.clientOptions, parsed);
        TrinoUri uri = console.clientOptions.getTrinoUri();
        try (QueryRunner runner = new QueryRunner(Theme.NONE, uri, console.clientOptions.toClientSession(uri), false, 100, 100)) {
            BdCli.attach(uri, runner);
            assertThat(BdRepl.prompt("bd", runner.getSession())).isEqualTo("bd:c48.uqp_biz> ");
            assertThat(BdRepl.prompt("bd", ClientSession.builder(runner.getSession()).catalog(null).build())).isEqualTo("bd:uqp_biz> ");

            String out = capture(() -> assertThat(BdRepl.handle("cid 10", runner, () -> {}).handled()).isTrue());
            assertThat(out).contains("已切换到 tpch");
            assertThat(runner.getSession().getCatalog()).contains("tpch");
            assertThat(runner.getSession().getSchema()).isEmpty();
            assertThat(BdCli.skipCompletion(runner.getSession())).isFalse();

            try (BdHistoryStore store = store()) {
                BdHistoryStore.SavedQuery query = new BdHistoryStore.SavedQuery();
                query.name = "daily";
                query.cid = "48";
                query.schema = "uqp_biz";
                query.sql = "SELECT * FROM daily_sales WHERE dt = '${dt}'";
                store.save(query, 1);
            }
            BdRepl.Action[] action = new BdRepl.Action[1];
            capture(() -> action[0] = BdRepl.handle("run daily dt=2026-11-30", runner, () -> {}));
            assertThat(action[0].handled()).isFalse();
            assertThat(action[0].statement()).contains("SELECT * FROM daily_sales WHERE dt = '2026-11-30';");
            assertThat(runner.getSession().getCatalog()).contains("c48");
            assertThat(runner.getSession().getSchema()).contains("uqp_biz");
            assertThat(BdCli.skipCompletion(runner.getSession())).isTrue();

            assertThat(capture(() -> BdRepl.handle("catalogs", runner, () -> {}))).contains("spark_default");
            assertThat(capture(() -> BdRepl.handle("history", runner, () -> {}))).contains("(0 rows)");
            assertThat(capture(() -> BdRepl.handle("help", runner, () -> {}))).contains("RERUN <id>", "USE [<catalog>.]<schema>");
            assertThat(BdRepl.handle("select 1", runner, () -> {}).handled()).isFalse();
            assertThat(BdRepl.handle("select 1", runner, () -> {}).statement()).isEmpty();
        }
    }

    @Test
    void replRunAndRerunRestoreCatalogOrUseExplicitOverride()
            throws Exception
    {
        assertThat(run("--execute", "SELECT 1").code).isZero();
        String defaultId;
        try (BdHistoryStore store = store()) {
            BdHistoryStore.Entry entry = store.latest().orElseThrow();
            assertThat(entry.catalog).isEmpty();
            defaultId = entry.id.toString();
        }
        assertThat(run("--catalog", "memory", "--schema", "tiny", "--execute", "SELECT 2").code).isZero();
        String memoryId;
        try (BdHistoryStore store = store()) {
            memoryId = store.latest().orElseThrow().id.toString();
        }
        BdEnv.override(env);
        Console console = new Console();
        CommandLine.ParseResult parsed = Trino.createCommandLine(console).parseArgs("--catalog", "tpch");
        BdCli.prepare(console.clientOptions, parsed);
        TrinoUri uri = console.clientOptions.getTrinoUri();
        try (QueryRunner runner = new QueryRunner(Theme.NONE, uri, console.clientOptions.toClientSession(uri), false, 100, 100)) {
            BdCli.attach(uri, runner);
            assertThat(BdRepl.handle("SAVE mem " + memoryId, runner, () -> {}).handled()).isTrue();
            assertThat(BdRepl.handle("RUN mem", runner, () -> {}).statement()).contains("SELECT 2;");
            assertThat(runner.getSession().getCatalog()).contains("memory");
            assertThat(runner.getSession().getSchema()).contains("tiny");
            assertThat(BdRepl.handle("RUN mem --catalog tpch", runner, () -> {}).statement()).contains("SELECT 2;");
            assertThat(runner.getSession().getCatalog()).contains("tpch");
            assertThat(BdRepl.handle("RERUN " + memoryId, runner, () -> {}).statement()).contains("SELECT 2;");
            assertThat(runner.getSession().getCatalog()).contains("memory");
            assertThat(BdRepl.handle("RERUN " + memoryId + " --catalog=tpch", runner, () -> {}).statement()).contains("SELECT 2;");
            assertThat(runner.getSession().getCatalog()).contains("tpch");
            assertThat(BdRepl.handle("RERUN " + defaultId, runner, () -> {}).statement()).contains("SELECT 1;");
            assertThat(runner.getSession().getCatalog()).isEmpty();
            assertThat(runner.getSession().getSchema()).isEmpty();
        }
    }

    @Test
    void completerProbesOnlyTrinoCatalogs()
            throws Exception
    {
        BdEnv.override(env);
        Console console = new Console();
        CommandLine.ParseResult parsed = Trino.createCommandLine(console).parseArgs("--cid", "48", "--schema", "uqp_biz");
        BdCli.prepare(console.clientOptions, parsed);
        TrinoUri uri = console.clientOptions.getTrinoUri();
        // the fake answers the probes with a bigint first column, which the completer's cache refresh only logs
        Logger cacheLog = Logger.getLogger("com.google.common.cache.LocalCache");
        Level cacheLogLevel = cacheLog.getLevel();
        cacheLog.setLevel(Level.OFF);
        try (QueryRunner runner = new QueryRunner(Theme.NONE, uri, console.clientOptions.toClientSession(uri), false, 100, 100);
                TableNameCompleter completer = new TableNameCompleter(runner)) {
            // c48 is a MySQL datasource: no SHOW FUNCTIONS or information_schema probes
            completer.populateCache();
            // a Trino catalog: both probes run (in the background)
            runner.setSession(ClientSession.builder(runner.getSession()).catalog("tpch").schema("tiny").build());
            completer.populateCache();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (gateway.calls("POST").size() < 2 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            Thread.sleep(300);
        }
        finally {
            cacheLog.setLevel(cacheLogLevel);
        }
        assertThat(gateway.calls("POST")).hasSize(2).allSatisfy(c -> assertThat(c.headers()).containsEntry("x-trino-catalog", "tpch"));
    }

    private static String capture(Runnable action)
    {
        PrintStream original = System.out;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        try {
            action.run();
        }
        finally {
            System.setOut(original);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    @Test
    void unknownSubcommandArgumentsAreUsageErrors()
    {
        assertThat(run("history", "--bogus").code).isEqualTo(2);
        assertThat(run("save", "x").code).isEqualTo(2);
        assertThat(run("save", "x", "--from", "1", "--sql", "SELECT 1").code).isEqualTo(2);
        // an option of "history" written before "top" / "export" would be ignored: refused like root options
        CliRun beforeTop = run("history", "--output-format", "JSON", "top");
        assertThat(beforeTop.code).isEqualTo(2);
        assertThat(beforeTop.stderr).contains("选项要写在子命令后面", "bd-cli history top");
        assertThat(run("history", "--cid", "30", "export", temp.resolve("x.json").toString()).code).isEqualTo(2);
        assertThat(temp.resolve("x.json")).doesNotExist();
        assertThat(gateway.calls).isEmpty();
    }

    @Test
    void helpListsTheSubcommands()
            throws Exception
    {
        CliRun help = run("--help");
        assertThat(help.code).isZero();
        assertThat(help.stdout).contains("bd-cli", "--cid", "--agent", "catalogs", "history", "rerun").doesNotContain("--server=");
        assertThat(Files.exists(temp.resolve("home").resolve("history.db"))).isFalse();
    }
}
