package io.trino.cli.bd;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.trino.cli.AlignedTablePrinter;
import io.trino.cli.ClientOptions;
import io.trino.cli.ClientOptions.OutputFormat;
import io.trino.cli.Theme;
import io.trino.cli.Trino.VersionProvider;
import io.trino.client.ClientTypeSignature;
import io.trino.client.Column;
import io.trino.client.uri.TrinoUri;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;
import picocli.CommandLine.Unmatched;

import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;

/** The subcommands of LLD 10.2: catalogs, history (top, export, import), save, run, rerun. */
@Command(
        name = "history",
        description = "查看本机的查询历史（最近的在前），或按 SQL 文本和表名全文搜索",
        subcommands = {BdHistoryCommand.Top.class, BdHistoryCommand.Export.class, BdHistoryCommand.Import.class},
        mixinStandardHelpOptions = true,
        versionProvider = VersionProvider.class)
public class BdHistoryCommand
        implements Callable<Integer>
{
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    @Spec
    CommandSpec spec;

    @Option(names = "--cid", paramLabel = "<cid>", description = "只看这个数据源（30 或 c30）")
    Optional<String> cid = Optional.empty();

    @Option(names = "--status", paramLabel = "<ok|fail>", description = "ok 只看成功的；fail 只看失败或取消的")
    Optional<String> status = Optional.empty();

    @Option(names = "--search", paramLabel = "<words>", description = "按 SQL 文本或表名全文搜索")
    Optional<String> search = Optional.empty();

    @Option(names = "--limit", paramLabel = "<n>", defaultValue = "20", description = "最多列出多少条（默认 ${DEFAULT-VALUE}）")
    int limit;

    @Option(names = "--output-format", paramLabel = "<format>", defaultValue = "ALIGNED", description = "JSON 输出 JSON，其他取值输出表格")
    OutputFormat outputFormat;

    @Override
    public Integer call()
            throws Exception
    {
        BdCli.requireOptionsAfterSubcommand(spec);
        positive(spec, "--limit", limit);
        List<BdHistoryStore.Entry> entries;
        try (BdHistoryStore store = openStore()) {
            entries = store.list(cid, status, search, limit);
        }
        catch (IllegalArgumentException e) {
            throw new ParameterException(spec.commandLine(), e.getMessage());
        }
        if (outputFormat == OutputFormat.JSON) {
            printJson(entries);
            return 0;
        }
        List<List<?>> rows = new ArrayList<>();
        for (BdHistoryStore.Entry e : entries) {
            rows.add(row(e.id, TIME.format(Instant.ofEpochSecond(e.executedAt)), e.cid, e.schema, e.status,
                    e.rowCount, e.elapsedMs, oneLine(e.sql, 80)));
        }
        printTable(List.of("id", "executed_at", "cid", "schema", "status", "rows", "elapsed_ms", "sql"),
                List.of("bigint", "varchar", "varchar", "varchar", "varchar", "bigint", "bigint", "varchar"), rows);
        return 0;
    }

    @Command(name = "top", description = "按使用次数和新近程度（半衰期 14 天）推荐本人常用的成功 SQL 和常用表",
            mixinStandardHelpOptions = true, versionProvider = VersionProvider.class)
    public static class Top
            implements Callable<Integer>
    {
        @Spec
        CommandSpec spec;

        @Option(names = "--cid", paramLabel = "<cid>", description = "只看这个数据源（30 或 c30）")
        Optional<String> cid = Optional.empty();

        @Option(names = "--table", paramLabel = "<table>", description = "只看用到这张表的 SQL")
        Optional<String> table = Optional.empty();

        @Option(names = "--days", paramLabel = "<n>", defaultValue = "30", description = "只看最近多少天（默认 ${DEFAULT-VALUE}）")
        int days;

        @Option(names = "--limit", paramLabel = "<n>", defaultValue = "10", description = "各列出多少条（默认 ${DEFAULT-VALUE}）")
        int limit;

        @Option(names = "--output-format", paramLabel = "<format>", defaultValue = "ALIGNED", description = "JSON 输出 JSON，其他取值输出表格")
        OutputFormat outputFormat;

        @Override
        public Integer call()
                throws Exception
        {
            BdCli.requireOptionsAfterSubcommand(spec);
            positive(spec, "--days", days);
            positive(spec, "--limit", limit);
            long now = System.currentTimeMillis() / 1000;
            List<BdHistoryStore.TopQuery> queries;
            List<BdHistoryStore.TopTable> tables;
            try (BdHistoryStore store = openStore()) {
                queries = store.topQueries(cid, table, days, limit, now);
                tables = store.topTables(cid, days, limit, now);
            }
            if (outputFormat == OutputFormat.JSON) {
                ObjectNode root = MAPPER.createObjectNode();
                root.set("queries", MAPPER.valueToTree(queries));
                root.set("tables", MAPPER.valueToTree(tables));
                printJson(root);
                return 0;
            }
            System.out.println("常用 SQL：");
            List<List<?>> rows = new ArrayList<>();
            for (BdHistoryStore.TopQuery q : queries) {
                rows.add(row(q.lastId, q.cid, q.schema, q.runs, String.format("%.2f", q.score), oneLine(q.sql, 80)));
            }
            printTable(List.of("last_id", "cid", "schema", "runs", "score", "sql"),
                    List.of("bigint", "varchar", "varchar", "bigint", "varchar", "varchar"), rows);
            System.out.println("常用表：");
            rows = new ArrayList<>();
            for (BdHistoryStore.TopTable t : tables) {
                rows.add(row(t.table, t.runs, String.format("%.2f", t.score)));
            }
            printTable(List.of("table", "runs", "score"), List.of("varchar", "bigint", "varchar"), rows);
            return 0;
        }
    }

    @Command(name = "export", description = "把书签和成功的历史导出成 JSON 文件（换机或无状态容器迁移用）",
            mixinStandardHelpOptions = true, versionProvider = VersionProvider.class)
    public static class Export
            implements Callable<Integer>
    {
        @Spec
        CommandSpec spec;

        @Parameters(index = "0", paramLabel = "<file>", description = "导出到这个文件（权限 0600）")
        Path file;

        @Override
        public Integer call()
                throws Exception
        {
            BdCli.requireOptionsAfterSubcommand(spec);
            try (BdHistoryStore store = openStore()) {
                store.exportTo(file, System.currentTimeMillis() / 1000);
            }
            System.out.println("已导出书签和成功的历史到 " + file.toAbsolutePath());
            return 0;
        }
    }

    @Command(name = "import", description = "导入 bd-cli history export 导出的文件：较新的书签覆盖旧的，已有的历史跳过",
            mixinStandardHelpOptions = true, versionProvider = VersionProvider.class)
    public static class Import
            implements Callable<Integer>
    {
        @Spec
        CommandSpec spec;

        @Parameters(index = "0", paramLabel = "<file>", description = "要导入的文件")
        Path file;

        @Override
        public Integer call()
                throws Exception
        {
            BdCli.requireOptionsAfterSubcommand(spec);
            int[] counts;
            try (BdHistoryStore store = openStore()) {
                counts = store.importFrom(file);
            }
            System.out.println("已导入 " + counts[0] + " 个书签、" + counts[1] + " 条历史");
            return 0;
        }
    }

    @Command(name = "save", description = "把历史或 SQL 保存到工作台，未配置 BD_CLI_WORKSPACE_URL 时存成本地书签",
            mixinStandardHelpOptions = true, versionProvider = VersionProvider.class)
    public static class Save
            implements Callable<Integer>
    {
        @Spec
        CommandSpec spec;

        @Parameters(index = "0", paramLabel = "<name>", description = "书签名：字母、数字、汉字、_ . -")
        String name;

        @Option(names = "--from", paramLabel = "<id>", description = "取这条历史（bd-cli history 里的 id）的 SQL、数据源和 schema")
        Optional<Long> from = Optional.empty();

        @Option(names = "--sql", paramLabel = "<sql>", description = "直接给出 SQL，可以用 $${变量} 占位，运行时用 --var 赋值")
        Optional<String> sql = Optional.empty();

        @Option(names = "--cid", paramLabel = "<cid>", description = "和 --sql 一起用：数据源")
        Optional<String> cid = Optional.empty();

        @Option(names = "--catalog", paramLabel = "<catalog>", description = "和 --sql 一起用：保存实际查询的 catalog")
        Optional<String> catalog = Optional.empty();

        @Option(names = "--schema", paramLabel = "<schema>", description = "和 --sql 一起用：默认 schema")
        Optional<String> schema = Optional.empty();

        @Option(names = "--desc", paramLabel = "<text>", description = "说明")
        Optional<String> description = Optional.empty();

        @Option(names = "--tags", paramLabel = "<tags>", description = "标签，逗号分隔")
        Optional<String> tags = Optional.empty();

        @Mixin
        BdWorkspaceCommand.Target target = new BdWorkspaceCommand.Target();

        @Option(names = "--request-id", paramLabel = "<key>", description = "工作台保存请求的幂等标识，重试时复用")
        Optional<String> requestId = Optional.empty();

        @Option(names = "--agent", description = "输出单行 JSON，包含实际保存位置")
        boolean agent;

        @Unmatched
        List<String> connectionOptions = new ArrayList<>();

        @Override
        public Integer call()
                throws Exception
        {
            BdCli.requireOptionsAfterSubcommand(spec);
            boolean remote = target.remote(spec);
            if (!remote && (requestId.isPresent() || !connectionOptions.isEmpty())) {
                throw new ParameterException(spec.commandLine(), "本地书签不接受 --request-id 或连接参数，请确认工作台配置");
            }
            if (!remote && !name.matches("[\\p{L}\\p{N}_.-]+")) {
                throw new ParameterException(spec.commandLine(), "书签名只能用字母、数字、汉字和 _ . -：" + name);
            }
            if (from.isPresent() == sql.isPresent()) {
                throw new ParameterException(spec.commandLine(), "请用 --from <历史 id> 或 --sql <SQL> 二选一指定书签内容");
            }
            if (from.isPresent() && (cid.isPresent() || catalog.isPresent() || schema.isPresent())) {
                throw new ParameterException(spec.commandLine(), "--from 会带上历史记录的数据源、catalog 和 schema，不能再指定这些选项");
            }
            if (!remote && cid.isPresent() && catalog.isPresent()) {
                throw new ParameterException(spec.commandLine(), "--cid 与 --catalog 不能同时使用");
            }
            BdHistoryStore.SavedQuery query = new BdHistoryStore.SavedQuery();
            query.name = name;
            query.description = description.orElse(null);
            query.tags = tags.orElse(null);
            if (from.isPresent()) {
                try (BdHistoryStore store = openStore()) {
                    BdHistoryStore.Entry entry = store.get(from.get())
                            .orElseThrow(() -> new ParameterException(spec.commandLine(), "找不到这条历史：" + from.get()));
                    if (entry.sqlTruncated) {
                        throw new ParameterException(spec.commandLine(), "这条历史的 SQL 超过 64KB，只保存了开头，不能存成书签");
                    }
                    query.cid = entry.cid;
                    query.catalog = entry.catalog;
                    query.schema = entry.schema;
                    query.engine = entry.engine;
                    query.sql = entry.sql;
                }
            }
            else {
                query.sql = stripTrailingSemicolons(sql.get());
                if (query.sql.isEmpty()) {
                    throw new ParameterException(spec.commandLine(), "--sql 不能为空");
                }
                query.catalog = catalog.orElse(null);
                query.cid = cid.map(BdHistoryStore::normalizeCid).orElse("");
                query.schema = schema.orElse(null);
                if (!remote) {
                    TrinoUri server = BdCli.configuredCatalogServer();
                    if (catalog.isPresent()) {
                        query.cid = BdCatalogClient.cidOf(server, catalog).orElse(catalog.get());
                    }
                    query.engine = BdCatalogClient.engineOf(server, query.cid).orElse(null);
                }
            }
            if (remote) {
                requireTrinoEngine(query.engine);
                try (BdWorkspaceClient client = new BdWorkspaceClient(connectionOptions)) {
                    ObjectNode saved = client.save(query, requestId);
                    if (agent) {
                        System.out.println(saved);
                    }
                    else {
                        System.out.println("已保存工作台查询 " + saved.path("name").asText() + "（"
                                + saved.path("id").asText() + "，所有者 " + saved.path("owner").asText() + "） "
                                + saved.path("url").asText());
                    }
                    return 0;
                }
            }
            try (BdHistoryStore store = openStore()) {
                store.save(query, System.currentTimeMillis() / 1000);
            }
            if (agent) {
                System.out.println(MAPPER.createObjectNode().put("target", "local").put("name", name).put("cid", query.cid));
                return 0;
            }
            System.out.println("已保存书签 " + name + "（cid=" + (query.cid.isEmpty() ? "默认" : query.cid)
                    + (query.schema == null ? "" : "，schema=" + query.schema) + "）");
            return 0;
        }
    }

    @Command(name = "run", description = "按 ID 或唯一名称只读运行工作台最新查询，未配置工作台时运行本地书签",
            mixinStandardHelpOptions = true, versionProvider = VersionProvider.class)
    public static class Run
            implements Callable<Integer>
    {
        @Spec
        CommandSpec spec;

        @Parameters(index = "0", paramLabel = "<name-or-id>", description = "工作台查询 ID、查询名或本地书签名")
        String name;

        @Mixin
        BdWorkspaceCommand.Target target = new BdWorkspaceCommand.Target();

        @Option(names = "--var", paramLabel = "<名称=值>", description = "给 $${名称} 占位赋值，可重复")
        Map<String, String> variables = new LinkedHashMap<>();

        @Option(names = "--dry-run", description = "只显示将要执行的 SQL 和数据源，不执行")
        boolean dryRun;

        @Unmatched
        List<String> queryOptions = new ArrayList<>();

        @Override
        public Integer call()
                throws Exception
        {
            BdCli.requireOptionsAfterSubcommand(spec);
            BdHistoryStore.SavedQuery query;
            boolean remote = target.remote(spec);
            if (remote) {
                BdCli.rejectWorkspaceTargetOverrides(spec, queryOptions);
                try (BdWorkspaceClient client = new BdWorkspaceClient(queryOptions)) {
                    query = client.latest(name);
                }
            }
            else {
                try (BdHistoryStore store = openStore()) {
                    query = store.saved(name).orElseThrow(() -> new ParameterException(spec.commandLine(), "找不到书签：" + name));
                }
                requireTrinoEngine(query.engine);
            }
            String sql;
            try {
                sql = remote ? BdSqlText.bindWorkspace(query.sql, variables) : BdSqlText.substitute(query.sql, variables);
            }
            catch (IllegalArgumentException e) {
                throw new ParameterException(spec.commandLine(), e.getMessage());
            }
            if (!remote && !dryRun) {
                try (BdHistoryStore store = openStore()) {
                    store.markUsed(name, System.currentTimeMillis() / 1000);
                }
            }
            return BdCli.runStatement(sql, query.cid, query.catalog, query.schema, queryOptions, dryRun, remote);
        }
    }

    @Command(name = "rerun", description = "在原来的数据源和 schema 上重跑一条历史；其他查询选项写在后面",
            mixinStandardHelpOptions = true, versionProvider = VersionProvider.class)
    public static class Rerun
            implements Callable<Integer>
    {
        @Spec
        CommandSpec spec;

        @Parameters(index = "0", paramLabel = "<id>", description = "历史 id（见 bd-cli history）")
        long id;

        @Option(names = "--dry-run", description = "只显示将要执行的 SQL 和数据源，不执行")
        boolean dryRun;

        @Unmatched
        List<String> queryOptions = new ArrayList<>();

        @Override
        public Integer call()
                throws Exception
        {
            BdCli.requireOptionsAfterSubcommand(spec);
            BdHistoryStore.Entry entry;
            try (BdHistoryStore store = openStore()) {
                entry = store.get(id).orElseThrow(() -> new ParameterException(spec.commandLine(), "找不到这条历史：" + id));
            }
            if (entry.sqlTruncated) {
                throw new ParameterException(spec.commandLine(), "这条历史的 SQL 超过 64KB，只保存了开头，不能重跑");
            }
            requireTrinoEngine(entry.engine);
            return BdCli.runStatement(entry.sql, entry.cid, entry.catalog, entry.schema, queryOptions, dryRun);
        }
    }

    @Command(name = "catalogs", description = "列出网关开放的数据源：cid、catalog、引擎方言；连接选项写在后面",
            mixinStandardHelpOptions = true, versionProvider = VersionProvider.class)
    public static class Catalogs
            implements Callable<Integer>
    {
        @Spec
        CommandSpec spec;

        @Option(names = "--output-format", paramLabel = "<format>", defaultValue = "ALIGNED", description = "JSON 输出 JSON 数组，其他取值输出表格")
        OutputFormat outputFormat;

        @Unmatched
        List<String> connectionOptions = new ArrayList<>();

        @Override
        public Integer call()
                throws Exception
        {
            BdCli.requireOptionsAfterSubcommand(spec);
            ClientOptions options = BdCli.clientOptions(connectionOptions);
            BdCli.connectionDefaults(options);
            List<BdCatalogClient.Entry> entries = BdCatalogClient.fetch(options.getTrinoUri());
            if (outputFormat == OutputFormat.JSON) {
                printJson(entries);
                return 0;
            }
            List<List<?>> rows = new ArrayList<>();
            for (BdCatalogClient.Entry e : entries) {
                rows.add(row(e.cid, e.catalog, e.engine, e.dialect, e.name));
            }
            printTable(List.of("cid", "catalog", "engine", "dialect", "name"),
                    List.of("varchar", "varchar", "varchar", "varchar", "varchar"), rows);
            return 0;
        }
    }

    // Older history may have no engine. An explicit engine survives even when the catalog is reassigned.
    static void requireTrinoEngine(String engine)
            throws IOException
    {
        if (engine != null && !engine.isBlank() && !"TRINO".equalsIgnoreCase(engine.strip())) {
            throw new IOException("该查询的原引擎为 " + engine.strip() + "，bd-cli 仅支持运行和转存 TRINO 分析查询");
        }
    }

    static BdHistoryStore openStore()
            throws Exception
    {
        return BdHistoryStore.open(BdEnv.historyDatabase());
    }

    private static void positive(CommandSpec spec, String option, int value)
    {
        if (value <= 0) {
            throw new ParameterException(spec.commandLine(), option + " 需要正整数");
        }
    }

    static void printTarget(String cid, String catalog, String schema, String sql)
    {
        System.out.println("数据源：" + (cid == null || cid.isEmpty() ? "默认" : cid) + (schema == null ? "" : "，schema：" + schema)
                + (catalog == null ? "" : "，catalog：" + catalog));
        System.out.println(sql);
    }

    private static List<?> row(Object... values)
    {
        List<Object> row = new ArrayList<>(values.length);
        for (Object value : values) {
            row.add(value);
        }
        return row;
    }

    private static String oneLine(String sql, int maxChars)
    {
        String text = sql == null ? "" : sql.replaceAll("\\s+", " ").strip();
        return text.length() <= maxChars ? text : text.substring(0, maxChars - 1) + "…";
    }

    private static String stripTrailingSemicolons(String sql)
    {
        String text = sql.strip();
        while (text.endsWith(";")) {
            text = text.substring(0, text.length() - 1).strip();
        }
        return text;
    }

    static void printJson(Object value)
            throws IOException
    {
        PrintStream out = System.out;
        out.println(MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(value));
        out.flush();
    }

    /** The same aligned table as query results, without colors. */
    static void printTable(List<String> names, List<String> types, List<List<?>> rows)
            throws IOException
    {
        List<Column> columns = new ArrayList<>();
        for (int i = 0; i < names.size(); i++) {
            columns.add(new Column(names.get(i), types.get(i), new ClientTypeSignature(types.get(i))));
        }
        Writer writer = new OutputStreamWriter(System.out, StandardCharsets.UTF_8);
        AlignedTablePrinter printer = new AlignedTablePrinter(columns, writer, Theme.NONE);
        printer.printRows(rows, true);
        printer.finish();
        writer.flush();
    }
}
