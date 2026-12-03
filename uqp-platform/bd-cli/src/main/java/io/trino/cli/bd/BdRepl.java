package io.trino.cli.bd;

import io.trino.cli.Help;
import io.trino.cli.QueryRunner;
import io.trino.client.ClientSession;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** The interactive prompt "bd:c30.sales>" and the REPL commands CATALOGS, CID, HISTORY, SAVE, RUN, RERUN (LLD 10.1). */
public final class BdRepl
{
    private static final String HELP = ""
            + "bd-cli commands (end each with ';'):\n"
            + "CATALOGS                  列出开放的数据源\n"
            + "CID <cid>                 切换到这个数据源（schema 清空）\n"
            + "HISTORY                   最近 20 条历史；HISTORY TOP 常用 SQL 和表；HISTORY <关键词> 全文搜索\n"
            + "SAVE <name> [<id>]        把一条历史（默认最近一条）存成书签\n"
            + "RUN <name> [k=v ...]      运行书签\n"
            + "RERUN <id>                在原来的数据源和 schema 上重跑一条历史\n";

    /** What the console does with a line. */
    public static final class Action
    {
        private static final Action NOT_MINE = new Action(false, Optional.empty());
        private static final Action DONE = new Action(true, Optional.empty());

        private final boolean handled;
        private final Optional<String> statement;

        private Action(boolean handled, Optional<String> statement)
        {
            this.handled = handled;
            this.statement = statement;
        }

        /** The line was a bd-cli command and is finished. */
        public boolean handled()
        {
            return handled;
        }

        /** RUN / RERUN: the statement the console executes instead of the line. */
        public Optional<String> statement()
        {
            return statement;
        }
    }

    private BdRepl() {}

    public static String prompt(String name, ClientSession session)
    {
        StringBuilder prompt = new StringBuilder(name);
        Optional<String> catalog = session.getCatalog();
        Optional<String> schema = session.getSchema();
        if (catalog.isPresent()) {
            prompt.append(':').append(catalog.get().replace("%", "%%"));
            schema.ifPresent(value -> prompt.append('.').append(value.replace("%", "%%")));
        }
        else {
            schema.ifPresent(value -> prompt.append(':').append(value.replace("%", "%%")));
        }
        return prompt.append("> ").toString();
    }

    /** {@code command} is the line without the trailing ';'. */
    public static Action handle(String command, QueryRunner runner, Runnable schemaChanged)
    {
        String[] words = command.strip().split("\\s+");
        String verb = words[0].toLowerCase(Locale.ROOT);
        try {
            switch (verb) {
                case "help":
                    System.out.println();
                    System.out.println(Help.getHelpText());
                    System.out.println(HELP);
                    return Action.DONE;
                case "catalogs":
                    return words.length == 1 ? catalogs() : Action.NOT_MINE;
                case "cid":
                    return cid(words, runner, schemaChanged);
                case "history":
                    return history(words);
                case "save":
                    return save(words);
                case "run":
                    return run(words, runner, schemaChanged);
                case "rerun":
                    return rerun(words, runner, schemaChanged);
                default:
                    return Action.NOT_MINE;
            }
        }
        catch (Exception e) {
            System.out.println(e.getMessage() == null ? e.toString() : BdCli.describe(e, BdCli.debug()));
            return Action.DONE;
        }
    }

    private static Action catalogs()
            throws Exception
    {
        List<List<?>> rows = new ArrayList<>();
        for (BdCatalogClient.Entry e : BdCatalogClient.fetch(BdCli.uri().orElseThrow())) {
            rows.add(Arrays.asList(e.cid, e.catalog, e.engine, e.dialect, e.name));
        }
        BdHistoryCommand.printTable(List.of("cid", "catalog", "engine", "dialect", "name"),
                List.of("varchar", "varchar", "varchar", "varchar", "varchar"), rows);
        return Action.DONE;
    }

    private static Action cid(String[] words, QueryRunner runner, Runnable schemaChanged)
    {
        if (words.length != 2) {
            System.out.println("用法：CID <cid>;");
            return Action.DONE;
        }
        switchTo(runner, words[1], Optional.empty(), schemaChanged);
        return Action.DONE;
    }

    private static Action history(String[] words)
            throws Exception
    {
        try (BdHistoryStore store = BdHistoryCommand.openStore()) {
            if (words.length == 2 && words[1].equalsIgnoreCase("top")) {
                long now = System.currentTimeMillis() / 1000;
                List<List<?>> rows = new ArrayList<>();
                for (BdHistoryStore.TopQuery q : store.topQueries(Optional.empty(), Optional.empty(), 30, 10, now)) {
                    rows.add(Arrays.asList(q.lastId, q.cid, q.schema, q.runs, oneLine(q.sql)));
                }
                BdHistoryCommand.printTable(List.of("last_id", "cid", "schema", "runs", "sql"),
                        List.of("bigint", "varchar", "varchar", "bigint", "varchar"), rows);
                return Action.DONE;
            }
            Optional<String> search = words.length > 1
                    ? Optional.of(String.join(" ", List.of(words).subList(1, words.length)))
                    : Optional.empty();
            List<List<?>> rows = new ArrayList<>();
            for (BdHistoryStore.Entry e : store.list(Optional.empty(), Optional.empty(), search, 20)) {
                rows.add(Arrays.asList(e.id, e.cid, e.schema, e.status, oneLine(e.sql)));
            }
            BdHistoryCommand.printTable(List.of("id", "cid", "schema", "status", "sql"),
                    List.of("bigint", "varchar", "varchar", "varchar", "varchar"), rows);
            return Action.DONE;
        }
    }

    private static Action save(String[] words)
            throws Exception
    {
        if (words.length < 2 || words.length > 3 || !words[1].matches("[\\p{L}\\p{N}_.-]+")) {
            System.out.println("用法：SAVE <name> [<历史 id>];");
            return Action.DONE;
        }
        try (BdHistoryStore store = BdHistoryCommand.openStore()) {
            Optional<BdHistoryStore.Entry> entry = words.length == 3 ? store.get(Long.parseLong(words[2])) : store.latest();
            if (entry.isEmpty() || entry.get().sqlTruncated) {
                System.out.println(entry.isEmpty() ? "找不到这条历史" : "这条历史的 SQL 超过 64KB，只保存了开头，不能存成书签");
                return Action.DONE;
            }
            BdHistoryStore.SavedQuery query = new BdHistoryStore.SavedQuery();
            query.name = words[1];
            query.cid = entry.get().cid;
            query.schema = entry.get().schema;
            query.engine = entry.get().engine;
            query.sql = entry.get().sql;
            store.save(query, System.currentTimeMillis() / 1000);
        }
        System.out.println("已保存书签 " + words[1]);
        return Action.DONE;
    }

    private static Action run(String[] words, QueryRunner runner, Runnable schemaChanged)
            throws Exception
    {
        if (words.length < 2) {
            System.out.println("用法：RUN <name> [k=v ...];");
            return Action.DONE;
        }
        Map<String, String> variables = new LinkedHashMap<>();
        for (int i = 2; i < words.length; i++) {
            int equals = words[i].indexOf('=');
            if (equals <= 0) {
                System.out.println("变量要写成 名称=值：" + words[i]);
                return Action.DONE;
            }
            variables.put(words[i].substring(0, equals), words[i].substring(equals + 1));
        }
        BdHistoryStore.SavedQuery query;
        String sql;
        try (BdHistoryStore store = BdHistoryCommand.openStore()) {
            Optional<BdHistoryStore.SavedQuery> saved = store.saved(words[1]);
            if (saved.isEmpty()) {
                System.out.println("找不到书签：" + words[1]);
                return Action.DONE;
            }
            query = saved.get();
            sql = BdSqlText.substitute(query.sql, variables);
            store.markUsed(query.name, System.currentTimeMillis() / 1000);
        }
        if (!query.cid.isEmpty()) {
            switchTo(runner, query.cid, Optional.ofNullable(query.schema), schemaChanged);
        }
        return new Action(false, Optional.of(sql + ";"));
    }

    private static Action rerun(String[] words, QueryRunner runner, Runnable schemaChanged)
            throws Exception
    {
        if (words.length != 2) {
            System.out.println("用法：RERUN <历史 id>;");
            return Action.DONE;
        }
        BdHistoryStore.Entry entry;
        try (BdHistoryStore store = BdHistoryCommand.openStore()) {
            Optional<BdHistoryStore.Entry> found = store.get(Long.parseLong(words[1]));
            if (found.isEmpty() || found.get().sqlTruncated) {
                System.out.println(found.isEmpty() ? "找不到这条历史" : "这条历史的 SQL 超过 64KB，只保存了开头，不能重跑");
                return Action.DONE;
            }
            entry = found.get();
        }
        if (!entry.cid.isEmpty()) {
            switchTo(runner, entry.cid, Optional.ofNullable(entry.schema), schemaChanged);
        }
        return new Action(false, Optional.of(entry.sql + ";"));
    }

    private static void switchTo(QueryRunner runner, String cid, Optional<String> schema, Runnable schemaChanged)
    {
        String catalog = BdCatalogClient.catalogFor(cid, () -> BdCli.uri().orElseThrow());
        runner.setSession(ClientSession.builder(runner.getSession())
                .catalog(catalog)
                .schema(schema.orElse(null))
                .build());
        schemaChanged.run();
        System.out.println("已切换到 " + catalog + schema.map(value -> "." + value).orElse(""));
    }

    private static String oneLine(String sql)
    {
        String text = sql == null ? "" : sql.replaceAll("\\s+", " ").strip();
        return text.length() <= 80 ? text : text.substring(0, 79) + "…";
    }
}
