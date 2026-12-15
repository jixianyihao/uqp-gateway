package io.trino.cli.bd;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.trino.cli.ClientOptions.OutputFormat;
import io.trino.cli.NullPrinter;
import io.trino.cli.OutputPrinter;
import io.trino.client.ClientTypeSignature;
import io.trino.client.Column;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** bd-cli end to end against an HTTPS Trino-protocol gateway: what is sent, printed, saved and cancelled. */
class TestBdCliQueries
{
    private static final ObjectMapper MAPPER = new ObjectMapper();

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
    }

    private CliRun run(String... args)
    {
        return CliRun.run(env, args);
    }

    private static boolean posix()
    {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    @Test
    void outputFileKeepsEveryResultSetInOneInvocation()
            throws Exception
    {
        Path script = temp.resolve("queries.sql");
        Files.writeString(script, "SELECT 1; SELECT 2;");
        Path results = temp.resolve("results.jsonl");
        Files.writeString(results, "previous invocation\n");
        gateway.rowsPerPage = 2;
        assertThat(run("--file", script.toString(), "--output-format", "JSON", "--output-file", results.toString()).code).isZero();
        List<String> lines = Files.readAllLines(results);
        assertThat(lines).hasSize(4);
        assertThat(lines.subList(0, 2)).isEqualTo(lines.subList(2, 4));
        assertThat(lines.get(0)).startsWith("{");
        assertThat(gateway.calls("POST")).hasSize(2);
    }

    @Test
    void pipedSqlIsReadToEofAndPropagatesTheQueryExitCode()
    {
        InputStream previous = System.in;
        try {
            System.setIn(new ByteArrayInputStream("SELECT broken".getBytes(StandardCharsets.UTF_8))
            {
                @Override
                public int available()
                {
                    return 0;
                }
            });
            gateway.errorName = "SYNTAX_ERROR";
            assertThat(run("--agent").code).isEqualTo(1);
            assertThat(gateway.submitted().body()).isEqualTo("SELECT broken");

            System.setIn(new ByteArrayInputStream(new byte[0]));
            assertThat(run("--agent").code).isZero();
            assertThat(gateway.calls("POST")).hasSize(1);
        }
        finally {
            System.setIn(previous);
        }
    }

    private static String mode(Path path)
            throws Exception
    {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(path));
    }

    private List<BdHistoryStore.Entry> history()
            throws Exception
    {
        try (BdHistoryStore store = BdHistoryStore.open(temp.resolve("home").resolve("history.db"))) {
            return store.list(Optional.empty(), Optional.empty(), Optional.empty(), 100);
        }
    }

    @Test
    void readOnlySchemaSessionAndTokenAreSentAndCidBecomesTheCatalog()
    {
        CliRun result = run("--read-only", "--cid", "48", "--schema", "uqp_biz", "--session-id", "s-1", "--execute", "SELECT 1");
        assertThat(result.code).as(result.toString()).isZero();
        FakeGateway.Call call = gateway.submitted();
        assertThat(call.body()).isEqualTo("SELECT 1");
        assertThat(call.headers())
                .containsEntry("x-uqp-read-only", "true")
                .containsEntry("x-trino-catalog", "c48")
                .containsEntry("x-trino-schema", "uqp_biz")
                .containsEntry("x-trino-client-info", "s-1")
                .containsEntry("x-trino-source", "bd-cli")
                .containsEntry("authorization", "Bearer person-alice")
                .doesNotContainKey("x-uqp-data-source");
        // the directory was asked once, with the caller's token
        assertThat(gateway.calls("GET").stream().filter(c -> c.path().equals("/uqp/v1/catalogs")).collect(Collectors.toList()))
                .singleElement()
                .satisfies(c -> assertThat(c.headers()).containsEntry("authorization", "Bearer person-alice"));
    }

    @Test
    void agentResolvesColdCatalogAndReusesTheSameMetadataForHistory()
            throws Exception
    {
        for (int i = 1; i <= 2; i++) {
            CliRun run = run("--agent", "--catalog", "memory", "--execute", "SELECT " + i);
            assertThat(run.code).as(run.toString()).isZero();
            JsonNode receipt = MAPPER.readTree(run.lines().getLast());
            assertThat(receipt.get("cid").asText()).isEqualTo("10");
            assertThat(receipt.get("engine").asText()).isEqualTo("TRINO");
            assertThat(receipt.get("warning").isNull()).isTrue();
            assertThat(gateway.calls("POST")).hasSize(i);
        }
        assertThat(gateway.calls("GET")).singleElement().satisfies(call -> {
            assertThat(call.path()).isEqualTo("/uqp/v1/catalogs");
            assertThat(call.headers()).containsEntry("authorization", "Bearer person-alice");
        });
        assertThat(history()).hasSize(2).allSatisfy(entry -> {
            assertThat(entry.cid).isEqualTo("10");
            assertThat(entry.engine).isEqualTo("TRINO");
            assertThat(entry.catalog).isEqualTo("memory");
        });
    }

    @Test
    void agentDirectoryFollowsEffectiveCredentialsAndNeverLeaksBetweenIdentities()
            throws Exception
    {
        assertThat(run("catalogs").code).isZero();
        gateway.catalogsBody = """
                [{"cid":"21","catalog":"memory","engine":"TRINO"}]
                """;
        CliRun other = run("--access-token", "other-reader", "--agent", "--catalog", "memory", "--execute", "SELECT 1");
        assertThat(other.code).isZero();
        assertThat(MAPPER.readTree(other.lines().getLast()).get("cid").asText()).isEqualTo("21");
        env.remove(BdEnv.TOKEN);
        // This stub deliberately accepts unauthenticated SQL. No directory lookup or cache reuse may follow.
        CliRun anonymous = run("--agent", "--catalog", "memory", "--execute", "SELECT 2");
        assertThat(anonymous.code).isZero();
        JsonNode receipt = MAPPER.readTree(anonymous.lines().getLast());
        assertThat(receipt.get("cid").isNull()).isTrue();
        assertThat(receipt.get("engine").isNull()).isTrue();
        assertThat(gateway.calls("GET")).extracting(call -> call.headers().get("authorization"))
                .containsExactly("Bearer person-alice", "Bearer other-reader");
        assertThat(gateway.calls("POST")).hasSize(2);
    }

    @Test
    void ambiguousCatalogAndDirectoryTimeoutPreserveSuccessWithoutResubmission()
            throws Exception
    {
        gateway.catalogsBody = """
                [{"cid":"10","catalog":"memory","engine":"TRINO"},{"cid":"20","catalog":"MEMORY","engine":"TRINO"}]
                """;
        CliRun ambiguous = run("--agent", "--catalog", "memory", "--max-rows", "1", "--execute", "SELECT 1");
        assertThat(ambiguous.code).isZero();
        JsonNode first = MAPPER.readTree(ambiguous.lines().getLast());
        assertThat(first.get("cid").isNull()).isTrue();
        assertThat(first.get("engine").isNull()).isTrue();
        assertThat(first.get("warning").asText()).contains("截断", "未能确定");
        gateway.catalogsBody = FakeGateway.CATALOGS;
        gateway.holdCatalogResponse = true;
        CliRun timeout = run("--agent", "--catalog", "tpch", "--execute", "SELECT 2");
        assertThat(timeout.code).as(timeout.toString()).isZero();
        JsonNode receipt = MAPPER.readTree(timeout.lines().getLast());
        assertThat(receipt.get("rowCount").asInt()).isEqualTo(gateway.rowsPerPage);
        assertThat(receipt.get("cid").isNull()).isTrue();
        assertThat(receipt.get("engine").isNull()).isTrue();
        assertThat(receipt.get("warning").asText()).contains("未能确定");
        assertThat(receipt.has("error")).isFalse();
        assertThat(gateway.calls("GET")).hasSize(2);
        assertThat(gateway.calls("POST")).hasSize(2);
    }

    @Test
    void failedQueryDoesNotRequestDirectoryMetadata()
            throws Exception
    {
        gateway.errorName = "SYNTAX_ERROR";
        CliRun result = run("--agent", "--catalog", "memory", "--execute", "SELEC 1");
        assertThat(result.code).isNotZero();
        assertThat(gateway.calls("GET")).isEmpty();
        assertThat(gateway.calls("POST")).hasSize(1);
    }

    @Test
    void trinoDatasourceIsReachedThroughItsOwnCatalogAndTheDirectoryIsCached()
    {
        assertThat(run("--cid", "10", "--execute", "SELECT 1").code).isZero();
        assertThat(run("--cid", "10", "--execute", "SELECT 2").code).isZero();
        assertThat(gateway.calls("POST")).extracting(c -> c.headers().get("x-trino-catalog")).containsExactly("tpch", "tpch");
        assertThat(gateway.calls("GET").stream().filter(c -> c.path().equals("/uqp/v1/catalogs")).count()).isEqualTo(1);
    }

    @Test
    void cidThatIsACatalogNameIsUsedAsIs()
    {
        assertThat(run("--cid", "spark_default", "--execute", "SELECT 1").code).isZero();
        assertThat(gateway.submitted().headers()).containsEntry("x-trino-catalog", "spark_default");
        assertThat(gateway.calls("GET")).isEmpty();
    }

    @Test
    void conflictingAndUnknownOptionsSendNothing()
    {
        CliRun conflict = run("--cid", "48", "--catalog", "c48", "--execute", "SELECT 1");
        assertThat(conflict.code).isEqualTo(1);
        assertThat(conflict.stderr).contains("--cid 与 --catalog 不能同时使用");
        CliRun unknown = run("--readonly", "--execute", "DELETE FROM orders");
        assertThat(unknown.code).isEqualTo(2);
        assertThat(unknown.stderr).contains("--readonly");
        CliRun negative = run("--max-rows", "-1", "--execute", "SELECT 1");
        assertThat(negative.code).isEqualTo(1);
        assertThat(negative.stderr).contains("非负整数");
        assertThat(gateway.calls).isEmpty();
    }

    @Test
    void humanRowCapCancelsTheQueryAtTheCap()
            throws Exception
    {
        gateway.pages = 5;
        gateway.slowFromPage = 3;
        long started = System.nanoTime();
        CliRun result = run("--cid", "48", "--max-rows", "15", "--output-format", "TSV", "--execute", "SELECT * FROM big_table");
        // the cap is noticed as soon as 16 rows are buffered, not at upstream's 3 s / 10,000-row flush
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(2500);
        assertThat(result.code).as(result.toString()).isZero();
        assertThat(result.lines()).hasSize(15).first().isEqualTo("1\t" + gateway.text(1));
        assertThat(gateway.calls("DELETE")).singleElement()
                .satisfies(c -> {
                    assertThat(c.path()).isEqualTo(FakeGateway.pagePath(3));
                    assertThat(c.headers()).containsEntry("authorization", "Bearer person-alice");
                });
        assertThat(result.stderr).contains("只输出了前 15 行", "查询已取消", "--output-file");
        BdHistoryStore.Entry entry = history().get(0);
        assertThat(entry.status).isEqualTo(BdHistoryStore.SUCCEEDED);
        assertThat(entry.truncated).isTrue();
    }

    @Test
    void agentModeSpillsTheFullResultAndEndsWithASummary()
            throws Exception
    {
        gateway.pages = 5;
        CliRun result = run("--cid", "10", "--agent", "--max-rows", "3", "--session-id", "agent-7", "--execute", "SELECT nationkey, name FROM tpch.tiny.nation");
        assertThat(result.code).as(result.toString()).isZero();
        List<String> lines = result.lines();
        assertThat(lines).hasSize(4);
        assertThat(MAPPER.readTree(lines.get(0)).get("name").asText()).isEqualTo(gateway.text(1));
        JsonNode summary = MAPPER.readTree(lines.get(3));
        assertThat(summary.get("queryId").asText()).isEqualTo("q1");
        assertThat(summary.get("cid").asText()).isEqualTo("10");
        assertThat(summary.get("engine").asText()).isEqualTo("TRINO");
        assertThat(summary.get("rowCount").asLong()).isEqualTo(50);
        assertThat(summary.get("truncated").asBoolean()).isTrue();
        assertThat(summary.get("warning").asText()).contains("只输出了前 3 行", "不要只根据输出的部分");
        assertThat(summary.has("error")).isFalse();
        Path spill = Path.of(summary.get("outputFile").asText());
        assertThat(spill.getParent()).isEqualTo(temp.resolve("home").resolve("tmp"));
        assertThat(spill.getFileName().toString()).isEqualTo("q1.jsonl");
        List<String> spilled = Files.readAllLines(spill, StandardCharsets.UTF_8);
        assertThat(spilled).hasSize(50);
        assertThat(MAPPER.readTree(spilled.get(49)).get("id").asLong()).isEqualTo(50);
        if (posix()) {
            assertThat(mode(spill)).isEqualTo("rw-------");
            assertThat(mode(spill.getParent())).isEqualTo("rwx------");
        }
        assertThat(gateway.calls("DELETE")).isEmpty();
        assertThat(gateway.submitted().headers())
                .containsEntry("x-uqp-read-only", "true")
                .containsEntry("x-trino-source", "bd-cli-agent")
                .containsEntry("x-trino-client-info", "agent-7");
        BdHistoryStore.Entry entry = history().get(0);
        assertThat(entry.caller).isEqualTo("agent");
        assertThat(entry.sessionId).isEqualTo("agent-7");
        assertThat(entry.cid).isEqualTo("10");
        assertThat(entry.engine).isEqualTo("TRINO");
        assertThat(entry.rowCount).isEqualTo(50);
        assertThat(entry.truncated).isTrue();
    }

    @Test
    void agentKeepsNoSpillFileWhenNothingWasCut()
            throws Exception
    {
        CliRun result = run("--cid", "48", "--agent", "--execute", "SELECT * FROM t");
        assertThat(result.code).as(result.toString()).isZero();
        assertThat(result.lines()).hasSize(11);
        JsonNode summary = MAPPER.readTree(result.lines().get(10));
        assertThat(summary.get("truncated").asBoolean()).isFalse();
        assertThat(summary.get("outputFile").isNull()).isTrue();
        assertThat(summary.get("warning").isNull()).isTrue();
        try (Stream<Path> files = Files.list(temp.resolve("home").resolve("tmp"))) {
            assertThat(files).isEmpty();
        }
    }

    @Test
    void unavailableSpillOnlyFailsWhenAgentLosesData()
            throws Exception
    {
        Files.createFile(Files.createDirectories(temp.resolve("home")).resolve("tmp"));
        CliRun complete = run("--agent", "--execute", "SELECT * FROM t");
        assertThat(complete.code).as(complete.toString()).isZero();
        JsonNode summary = MAPPER.readTree(complete.lines().get(10));
        assertThat(summary.has("error")).isFalse();
        assertThat(summary.get("rowCount").asLong()).isEqualTo(10);
        assertThat(summary.get("warning").isNull()).isTrue();
        assertThat(summary.get("outputFile").isNull()).isTrue();

        // All rows arrived, but stdout contains only the beginning of each text cell.
        CliRun clipped = run("--agent", "--max-cell-chars", "1", "--execute", "SELECT * FROM t");
        assertThat(clipped.code).as(clipped.toString()).isEqualTo(1);
        summary = MAPPER.readTree(clipped.lines().get(10));
        assertThat(summary.at("/error/code").asText()).isEqualTo("RESULT_SPILL_FAILED");
        assertThat(summary.get("rowCount").asLong()).isEqualTo(10);
        assertThat(summary.get("outputFile").isNull()).isTrue();
        assertThat(summary.get("truncated").asBoolean()).isTrue();
    }

    @Test
    void unavailableSpillAndEarlyCancelLeaveTotalUnknown()
            throws Exception
    {
        Files.createFile(Files.createDirectories(temp.resolve("home")).resolve("tmp"));
        gateway.pages = 5;
        gateway.slowFromPage = 3;
        CliRun result = run("--agent", "--max-rows", "15", "--execute", "SELECT * FROM t");
        assertThat(result.code).as(result.toString()).isEqualTo(1);
        JsonNode summary = MAPPER.readTree(result.lines().get(15));
        assertThat(summary.at("/error/code").asText()).isEqualTo("RESULT_SPILL_FAILED");
        assertThat(summary.get("rowCount").isNull()).isTrue();
        assertThat(summary.get("outputFile").isNull()).isTrue();
        assertThat(summary.get("warning").asText()).contains("其余数据没有读取", "完整结果没能保存");
        assertThat(gateway.calls("DELETE")).hasSize(1);
        BdHistoryStore.Entry entry = history().get(0);
        assertThat(entry.status).isEqualTo(BdHistoryStore.FAILED);
        assertThat(entry.errorCode).isEqualTo("RESULT_SPILL_FAILED");
        assertThat(entry.rowCount).isNull();
    }

    @Test
    void agentCellCapKeepsTheFullValueInTheSpillFile()
            throws Exception
    {
        gateway.textSize = 2000;
        CliRun result = run("--cid", "48", "--agent", "--execute", "SELECT * FROM docs");
        assertThat(result.code).as(result.toString()).isZero();
        String shown = MAPPER.readTree(result.lines().get(0)).get("name").asText();
        assertThat(shown).hasSize(500 + BdAgentGuard.CELL_TRUNCATED.length()).endsWith(BdAgentGuard.CELL_TRUNCATED);
        JsonNode summary = MAPPER.readTree(result.lines().get(result.lines().size() - 1));
        assertThat(summary.get("truncated").asBoolean()).isTrue();
        assertThat(summary.get("warning").asText()).contains("单元格超过 500 个字符");
        List<String> spilled = Files.readAllLines(Path.of(summary.get("outputFile").asText()), StandardCharsets.UTF_8);
        assertThat(MAPPER.readTree(spilled.get(0)).get("name").asText()).isEqualTo(gateway.text(1));
    }

    @Test
    void agentByteCapBoundsStdout()
            throws Exception
    {
        gateway.pages = 5;
        gateway.textSize = 2000;
        CliRun result = run("--cid", "48", "--agent", "--max-rows", "0", "--max-cell-chars", "0", "--execute", "SELECT * FROM wide");
        assertThat(result.code).as(result.toString()).isZero();
        List<String> lines = result.lines();
        String rows = String.join("\n", lines.subList(0, lines.size() - 1)) + "\n";
        assertThat(rows.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(65536);
        assertThat(lines.size() - 1).isBetween(20, 49);
        JsonNode summary = MAPPER.readTree(lines.get(lines.size() - 1));
        assertThat(summary.get("rowCount").asLong()).isEqualTo(50);
        assertThat(summary.get("truncated").asBoolean()).isTrue();
    }

    @Test
    void outputFileReceivesTheWholeResultWithoutCancelling()
            throws Exception
    {
        gateway.pages = 5;
        Path file = temp.resolve("full.csv");
        CliRun result = run("--cid", "48", "--max-rows", "5", "--output-file", file.toString(), "--execute", "SELECT * FROM t");
        assertThat(result.code).as(result.toString()).isZero();
        assertThat(result.lines()).hasSize(5);
        assertThat(Files.readAllLines(file)).hasSize(50).first().isEqualTo("\"1\",\"" + gateway.text(1) + "\"");
        assertThat(gateway.calls("DELETE")).isEmpty();
        assertThat(result.stderr).contains("完整结果（50 行）在 " + file.toAbsolutePath());
        if (posix()) {
            assertThat(mode(file)).isEqualTo("rw-------");
        }
    }

    @Test
    void queryFailureIsReportedAndRecorded()
            throws Exception
    {
        gateway.errorName = "SYNTAX_ERROR";
        CliRun human = run("--cid", "48", "--execute", "SELEC 1");
        assertThat(human.code).isEqualTo(1);
        assertThat(human.stderr).contains("Query q1 failed: line 1:1: mismatched input");
        BdHistoryStore.Entry entry = history().get(0);
        assertThat(entry.status).isEqualTo(BdHistoryStore.FAILED);
        assertThat(entry.errorCode).isEqualTo("SYNTAX_ERROR");

        CliRun agent = run("--cid", "48", "--agent", "--execute", "SELEC 1");
        assertThat(agent.code).isEqualTo(1);
        JsonNode summary = MAPPER.readTree(agent.lines().get(agent.lines().size() - 1));
        assertThat(summary.get("error").get("code").asText()).isEqualTo("SYNTAX_ERROR");
    }

    @Test
    void readOnlyRejectionIsRecordedWithTheGatewaysReason()
            throws Exception
    {
        // what the gateway answers for a write under X-Uqp-Read-Only: a failed Trino query whose message names the reason
        gateway.errorName = "NOT_SUPPORTED";
        gateway.errorMessage = "[READ_ONLY_MODE] 只读模式下不能执行写语句";
        CliRun result = run("--cid", "48", "--schema", "uqp_biz", "--agent", "--execute", "DELETE FROM daily_sales WHERE id = 1");
        assertThat(result.code).isEqualTo(1);
        assertThat(result.stderr).contains("[READ_ONLY_MODE] 只读模式下不能执行写语句");
        JsonNode summary = MAPPER.readTree(result.lines().get(result.lines().size() - 1));
        assertThat(summary.get("error").get("code").asText()).isEqualTo("READ_ONLY_MODE");
        assertThat(gateway.submitted().headers()).containsEntry("x-uqp-read-only", "true");
        assertThat(history().get(0).errorCode).isEqualTo("READ_ONLY_MODE");
    }

    @Test
    void gatewayRejectionShowsTheGatewaysReason()
            throws Exception
    {
        gateway.submitStatus = 403;
        gateway.submitBody = "{\"code\":\"SOURCE_NOT_ALLOWED\",\"message\":\"来源 10.1.2.3 不在允许的网段\"}";
        CliRun result = run("--cid", "48", "--execute", "SELECT 1");
        assertThat(result.code).isEqualTo(1);
        assertThat(result.stderr)
                .contains("网关拒绝了请求（HTTP 403 SOURCE_NOT_ALLOWED）：来源 10.1.2.3 不在允许的网段")
                .doesNotContain("127.0.0.1")
                .doesNotContain("JsonResponse");
        BdHistoryStore.Entry entry = history().get(0);
        assertThat(entry.status).isEqualTo(BdHistoryStore.FAILED);
        assertThat(entry.errorCode).isEqualTo("SOURCE_NOT_ALLOWED");

        gateway.submitStatus = 401;
        gateway.submitBody = "{\"code\":\"TOKEN_INVALID\",\"message\":\"token 无效或已过期\"}";
        CliRun unauthorized = run("--cid", "48", "--agent", "--execute", "SELECT 1");
        assertThat(unauthorized.code).isEqualTo(1);
        assertThat(unauthorized.stderr).contains("认证失败（HTTP 401 TOKEN_INVALID）：token 无效或已过期");
        JsonNode summary = MAPPER.readTree(unauthorized.lines().get(unauthorized.lines().size() - 1));
        assertThat(summary.get("error").get("code").asText()).isEqualTo("TOKEN_INVALID");
    }

    @Test
    void historyProblemsNeverBlockTheQuery()
            throws Exception
    {
        Path blocker = Files.writeString(temp.resolve("not-a-directory"), "x");
        env.put(BdEnv.HOME, blocker.resolve("home").toString());
        CliRun result = run("--cid", "spark_default", "--output-format", "TSV", "--execute", "SELECT 1");
        assertThat(result.code).as(result.toString()).isZero();
        assertThat(result.lines()).hasSize(10);
        assertThat(result.stderr).contains("警告：本地查询历史没有保存");
    }

    @Test
    void gatewayCertificateMustChainToTheInternalCa()
            throws Exception
    {
        // the rotation bundle holds two roots with the same subject; the server is signed by the second
        assertThat(run("--cid", "48", "--execute", "SELECT 1").code).isZero();
        env.put(BdEnv.CA_FILE, TestCerts.oldRoot().toString());
        CliRun result = run("--cid", "spark_default", "--execute", "SELECT 1");
        assertThat(result.code).isEqualTo(1);
        assertThat(result.stderr).contains("无法与网关建立可信的 HTTPS 连接");
        env.put(BdEnv.CA_FILE, temp.resolve("missing.pem").toString());
        CliRun missing = run("--cid", "spark_default", "--execute", "SELECT 1");
        assertThat(missing.code).isEqualTo(1);
        assertThat(missing.stderr).contains("找不到 CA 证书文件");
    }

    @Test
    void explicitTruststoreIsUsedAsIs()
            throws Exception
    {
        // upstream behaviour: only the given store is trusted, even though the CA file would trust the gateway
        CliRun oldRootOnly = run("--cid", "spark_default", "--truststore-path", TestCerts.oldRoot().toString(), "--execute", "SELECT 1");
        assertThat(oldRootOnly.code).isEqualTo(1);
        assertThat(oldRootOnly.stderr).contains("无法与网关建立可信的 HTTPS 连接");
        // and the built-in trust is not set up at all, so a broken CA file setting does not matter
        env.put(BdEnv.CA_FILE, temp.resolve("missing.pem").toString());
        CliRun newRoot = run("--cid", "48", "--truststore-path", TestCerts.directory().resolve("ca2.pem").toString(), "--execute", "SELECT 1");
        assertThat(newRoot.code).as(newRoot.toString()).isZero();
        assertThat(gateway.submitted().headers()).containsEntry("x-trino-catalog", "c48");
    }

    @Test
    void configFilesAreSearchedInOrder()
            throws Exception
    {
        // the environment only fills what neither the command line nor a config file sets (nothing listens on port 9)
        env.put(BdEnv.TOKEN, "from-environment");
        env.put(BdEnv.SERVER, "https://127.0.0.1:9");
        Path trinoConfig = temp.resolve("user").resolve(".trino_config");
        Files.createDirectories(trinoConfig.getParent());
        Files.writeString(trinoConfig, "server=" + gateway.url() + "\naccess-token=from-trino-config\n");
        assertThat(run("--cid", "spark_default", "--execute", "SELECT 1").code).isZero();

        Path bdConfig = temp.resolve("home").resolve("config");
        Files.writeString(bdConfig, "server=" + gateway.url() + "\naccess-token=from-bd-config\n");
        assertThat(run("--cid", "spark_default", "--execute", "SELECT 1").code).isZero();

        Path explicit = temp.resolve("explicit.properties");
        Files.writeString(explicit, "server=" + gateway.url() + "\naccess-token=from-bd-cli-config\n");
        env.put(BdEnv.CONFIG, explicit.toString());
        assertThat(run("--cid", "spark_default", "--execute", "SELECT 1").code).isZero();
        assertThat(run("--cid", "spark_default", "--access-token", "from-command-line", "--execute", "SELECT 1").code).isZero();

        assertThat(gateway.calls("POST")).extracting(c -> c.headers().get("authorization"))
                .containsExactly("Bearer from-trino-config", "Bearer from-bd-config", "Bearer from-bd-cli-config", "Bearer from-command-line");
    }

    @Test
    void tokenFromTheEnvironmentOnlyWhenNoConfigHasOne()
            throws Exception
    {
        Files.createDirectories(temp.resolve("home"));
        Files.writeString(temp.resolve("home").resolve("config"), "output-format=TSV\n");
        CliRun result = run("--cid", "spark_default", "--execute", "SELECT 1");
        assertThat(result.code).as(result.toString()).isZero();
        assertThat(result.lines().get(0)).isEqualTo("1\t" + gateway.text(1));
        assertThat(gateway.submitted().headers()).containsEntry("authorization", "Bearer person-alice");
    }

    @Test
    void historyKeepsTheLldColumns()
            throws Exception
    {
        assertThat(run("--cid", "48", "--schema", "uqp_biz", "--execute", "SELECT region, SUM(gmv) FROM daily_sales JOIN shops ON x GROUP BY 1").code).isZero();
        BdHistoryStore.Entry entry = history().get(0);
        assertThat(entry.queryId).isEqualTo("q1");
        assertThat(entry.cid).isEqualTo("48");
        assertThat(entry.schema).isEqualTo("uqp_biz");
        assertThat(entry.engine).isEqualTo("MYSQL");
        assertThat(entry.tables).isEqualTo("daily_sales,shops");
        assertThat(entry.status).isEqualTo(BdHistoryStore.SUCCEEDED);
        assertThat(entry.elapsedMs).isEqualTo(42);
        assertThat(entry.rowCount).isEqualTo(10);
        assertThat(entry.caller).isEqualTo("human");
        if (posix()) {
            assertThat(mode(temp.resolve("home").resolve("history.db"))).isEqualTo("rw-------");
            assertThat(mode(temp.resolve("home"))).isEqualTo("rwx------");
        }
    }

    @Test
    void agentSpillCapStopsWritingAndCancelsRunawayQuery()
            throws Exception
    {
        env.put(BdEnv.MAX_SPILL_BYTES, "400");
        gateway.pages = 10;
        gateway.slowFromPage = 4;
        CliRun result = run("--cid", "48", "--agent", "--max-rows", "3", "--execute", "SELECT * FROM runaway");
        assertThat(result.code).as(result.toString()).isZero();
        assertThat(gateway.calls("DELETE")).hasSize(1);
        List<String> lines = result.lines();
        JsonNode summary = MAPPER.readTree(lines.get(lines.size() - 1));
        assertThat(summary.get("truncated").asBoolean()).isTrue();
        assertThat(summary.get("rowCount").isNull()).isTrue();
        assertThat(summary.get("warning").asText()).contains("临时结果文件已达上限", "查询已取消");
        if (!summary.get("outputFile").isNull()) {
            Path spill = Path.of(summary.get("outputFile").asText());
            assertThat(Files.size(spill)).isLessThanOrEqualTo(400L);
            for (String line : Files.readAllLines(spill, StandardCharsets.UTF_8)) {
                assertThat(MAPPER.readTree(line).has("id")).isTrue();
            }
        }
    }

    @Test
    void initialStatusAdvanceErrorSurfacesGatewayReason()
            throws Exception
    {
        gateway.pages = 2;
        gateway.omitInitialData = true;
        gateway.nextPageStatus = 403;
        gateway.nextPageBody = "{\"code\":\"TABLE_DENIED\",\"message\":\"无权访问敏感表\"}";
        CliRun result = run("--cid", "48", "--progress=false", "--execute", "SELECT * FROM secret");
        assertThat(result.code).isEqualTo(1);
        assertThat(result.stderr)
                .contains("网关拒绝了请求（HTTP 403 TABLE_DENIED）：无权访问敏感表")
                .doesNotContain("Query is gone");
        BdHistoryStore.Entry entry = history().get(0);
        assertThat(entry.status).isEqualTo(BdHistoryStore.FAILED);
        assertThat(entry.errorCode).isEqualTo("TABLE_DENIED");
    }

    @Test
    void warnsWhenConfigFileIsReadableByGroupOrOthers()
            throws Exception
    {
        if (!posix()) {
            return;
        }
        Path config = temp.resolve("permissive.properties");
        Files.writeString(config, "server=" + gateway.url() + "\naccess-token=secret-token\n");
        Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rw-r--r--"));
        env.put(BdEnv.CONFIG, config.toString());

        CliRun loose = run("--cid", "spark_default", "--execute", "SELECT 1");
        assertThat(loose.code).isZero();
        assertThat(loose.stderr).contains("权限过于宽松", "chmod 600");

        Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rw-------"));
        CliRun tight = run("--cid", "spark_default", "--execute", "SELECT 1");
        assertThat(tight.code).isZero();
        assertThat(tight.stderr).doesNotContain("权限过于宽松");
    }

    @Test
    void bdFilesRejectsSymlinksAndTightensExistingFileMode()
            throws Exception
    {
        if (!posix()) {
            return;
        }
        Path targetDir = Files.createDirectories(temp.resolve("real-dir"));
        Path dirLink = Files.createSymbolicLink(temp.resolve("dir-link"), targetDir);
        assertThatThrownBy(() -> BdFiles.directory(dirLink))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("符号链接");

        Path targetFile = Files.writeString(temp.resolve("real-file.txt"), "hello");
        Path fileLink = Files.createSymbolicLink(temp.resolve("file-link.txt"), targetFile);
        assertThatThrownBy(() -> BdFiles.newWriter(fileLink))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("符号链接");

        Files.setPosixFilePermissions(targetFile, PosixFilePermissions.fromString("rw-r--r--"));
        try (Writer writer = BdFiles.newWriter(targetFile)) {
            writer.write("updated");
        }
        assertThat(mode(targetFile)).isEqualTo("rw-------");
    }

    @Test
    void closeFullAlwaysClosesWriterWhenFinishThrows()
            throws Exception
    {
        Path out = temp.resolve("out.jsonl");
        BdSettings settings = new BdSettings(false, 0, 0, 0, Optional.of(out), Optional.empty(), false, false);
        BdAgentGuard guard = new BdAgentGuard(settings, null, "SELECT 1", null, Optional.empty(), Optional.empty());
        AtomicReference<Writer> capturedWriter = new AtomicReference<>();
        OutputPrinter guarded = guard.wrap(new NullPrinter(), OutputFormat.JSON, List.of(new Column("a", "bigint", new ClientTypeSignature("bigint"))), writer -> {
            capturedWriter.set(writer);
            return new OutputPrinter()
            {
                @Override
                public void printRows(List<List<?>> rows, boolean complete) {}

                @Override
                public void finish()
                        throws IOException
                {
                    throw new IOException("finish boom");
                }
            };
        });
        assertThatThrownBy(guarded::finish)
                .isInstanceOf(IOException.class)
                .hasMessage("finish boom");
        assertThatThrownBy(() -> capturedWriter.get().write("after close"))
                .isInstanceOf(IOException.class);
    }
}
