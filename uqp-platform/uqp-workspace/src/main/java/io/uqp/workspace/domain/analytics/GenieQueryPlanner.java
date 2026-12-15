package io.uqp.workspace.domain.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import io.trino.sql.parser.SqlParser;
import io.trino.sql.tree.AllColumns;
import io.trino.sql.tree.FunctionCall;
import io.trino.sql.tree.Node;
import io.trino.sql.tree.Parameter;
import io.trino.sql.tree.Query;
import io.trino.sql.tree.Table;
import io.trino.sql.tree.TableFunctionInvocation;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.support.SqlSafetyGuard;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.uqp.workspace.support.StoreSupport.str;

/** Stateless, caller-scoped planning. Nothing from a previous turn is SQL or a permission grant. */
final class GenieQueryPlanner
{
    private static final String COUNT = "count";
    private static final String DEFAULT_DATE_COLUMN = "dt";
    private static final int MAX_GROUPS = 4;
    private static final Set<String> METRICS = Set.of(COUNT);
    private static final Set<String> CONTEXT_KEYS = Set.of("table", "metric", "dateColumn", "from", "to", "groupBy");
    private static final Pattern IDENT = Pattern.compile("[a-z_][a-z0-9_]{0,127}");
    private static final Pattern QUALIFIED = Pattern.compile("(?<![a-z0-9_.])[a-z_][a-z0-9_]*(?:\\.[a-z_][a-z0-9_]*){1,2}(?![a-z0-9_.])");
    private static final Pattern DAY = Pattern.compile("(?<!\\d)\\d{4}-\\d{2}-\\d{2}(?!\\d)");
    private static final Pattern PERIOD = Pattern.compile("(?:最近|过去|近)\\s*([1-9][0-9]{0,2}|七)\\s*(?:天|个完整自然日)");
    private static final Pattern DATE_RANGE = Pattern.compile("(?:从\\s*)?" + DAY.pattern() + "\\s*(?:至|到|~|～|—|–|-)\\s*" + DAY.pattern());
    private static final Pattern RELATIVE = Pattern.compile("今天|昨天|昨日|前天|上周|上星期|上个完整自然周");
    private static final Pattern SAME_PERIOD = Pattern.compile("同一时间段|同一时段|相同时间段|同一日期范围|相同日期范围");
    private static final Pattern ROW_COUNT = Pattern.compile("(?<![a-z_])count(?![a-z_])|总行数|行数|记录数|多少条(?:记录)?");
    private static final Pattern GROUP_CLAUSE = Pattern.compile(
            "(?:再?按|分组|group\\s+by)\\s*([a-z_][a-z0-9_]{0,127}(?:\\s*(?:,|、|和|与|及)\\s*[a-z_][a-z0-9_]{0,127})*)");
    private static final Pattern OPEN_QUESTION = Pattern.compile("趋势|均值|平均|金额|中位数|汇总|排行|最多|最少|最大|最小|总量|活跃|分布|同比|环比|占比|率|top|median|average|sum|mean|trend");
    private static final SqlParser PARSER = new SqlParser();

    record Source(String catalog, String schema, String table)
    {
        String name()
        {
            return (catalog.isEmpty() ? "" : catalog + ".") + schema + "." + table;
        }

        boolean matches(String reference)
        {
            return name().equals(reference) || table.equals(reference) || (schema + "." + table).equals(reference);
        }
    }

    private record Dates(LocalDate from, LocalDate to)
    {
        Dates
        {
            if (from.getYear() < 1 || to.isBefore(from)) throw invalidContext();
        }

        String phrase() { return from.equals(to) ? from.toString() : from + "至" + to; }
    }

    private record Context(Source source, String metric, String dateColumn, Dates dates, List<String> groups)
    {
        String resolvedDateColumn() { return dateColumn.isEmpty() ? DEFAULT_DATE_COLUMN : dateColumn; }

        Map<String, Object> view()
        {
            Map<String, Object> view = new LinkedHashMap<>();
            if (source != null) view.put("table", source.name());
            if (!metric.isEmpty()) view.put("metric", metric);
            if (!dateColumn.isEmpty()) view.put("dateColumn", dateColumn);
            if (dates != null) {
                view.put("from", dates.from().toString());
                view.put("to", dates.to().toString());
            }
            if (!groups.isEmpty() || !metric.isEmpty()) view.put("groupBy", groups);
            return view;
        }

        String question(Dates period)
        {
            StringBuilder question = new StringBuilder(period == null ? "" : period.phrase() + " ");
            question.append("统计 ").append(source.name()).append(" ");
            if (!groups.isEmpty()) {
                question.append("按 ").append(String.join(" 和 ", groups)).append(" 分组的");
            }
            return question.append("总行数").toString();
        }
    }

    record Plan(Context context, String clarification, List<Map<String, String>> choices)
    {
        Source source() { return context.source(); }
        boolean usesModel() { return clarification.isEmpty() && context.metric().isEmpty(); }
        boolean controlledAggregate() { return clarification.isEmpty() && METRICS.contains(context.metric()); }
        String valueColumn() { return "total_rows"; }

        Map<String, Object> analysis()
        {
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("context", context.view());
            if (!choices.isEmpty()) info.put("choices", choices);
            if (!context.metric().isEmpty()) {
                info.put("formula", "COUNT(*)");
                info.put("valueColumn", valueColumn());
            }
            return info;
        }

        boolean supportedBy(Map<String, String> columns)
        {
            if (columns.isEmpty() || !columns.keySet().containsAll(context.groups())) return false;
            if (context.dates() != null) {
                String type = columns.getOrDefault(context.resolvedDateColumn(), "").toLowerCase(Locale.ROOT);
                if (!type.equals("date") && !type.startsWith("timestamp")) return false;
            }
            return true;
        }

        String sql()
        {
            if (usesModel() || !clarification.isEmpty()) throw new IllegalStateException("No built-in query");
            String keys = String.join(", ", context.groups());
            StringBuilder sql = new StringBuilder("SELECT ");
            if (!keys.isEmpty()) sql.append(keys).append(", ");
            sql.append("COUNT(*) AS ").append(valueColumn()).append("\nFROM ").append(source().name());
            Dates dates = context.dates();
            if (dates != null) {
                sql.append("\nWHERE ").append(context.resolvedDateColumn())
                        .append(" BETWEEN DATE '").append(dates.from()).append("' AND DATE '").append(dates.to()).append("'");
            }
            if (!keys.isEmpty()) {
                sql.append("\nGROUP BY ").append(keys)
                        .append("\nORDER BY ").append(valueColumn()).append(" DESC, ").append(keys).append(" LIMIT 100");
            }
            return sql.toString();
        }
    }

    private final List<Source> sources;
    private final LocalDate today;

    GenieQueryPlanner(Map<String, Object> space)
    {
        this(space, LocalDate.now(ZoneId.of("Asia/Shanghai")));
    }

    GenieQueryPlanner(Map<String, Object> space, LocalDate today)
    {
        this.today = today;
        String catalog = str(space.get("catalog")).strip().toLowerCase(Locale.ROOT);
        String schema = str(space.get("schema")).strip().toLowerCase(Locale.ROOT);
        var bound = new LinkedHashSet<Source>();
        JsonNode tables = WorkspaceJson.MAPPER.valueToTree(space.get("tables"));
        if (tables.isArray()) {
            for (JsonNode item : tables) {
                String[] parts = item.asText("").strip().toLowerCase(Locale.ROOT).split("\\.", -1);
                if (parts.length > 3) continue;
                String c = parts.length == 3 ? parts[0] : catalog;
                String s = parts.length >= 2 ? parts[parts.length - 2] : schema;
                String t = parts[parts.length - 1];
                if ((!c.isEmpty() || parts.length == 3) && !IDENT.matcher(c).matches()) continue;
                if (IDENT.matcher(s).matches() && IDENT.matcher(t).matches()) bound.add(new Source(c, s, t));
            }
        }
        sources = List.copyOf(bound);
    }

    private static WorkspaceApiException invalidContext()
    {
        return WorkspaceApiException.badRequest("INVALID_GENIE_CONTEXT", "请核对上下文的表、指标、日期列、分组和起止日期，日期格式为 yyyy-MM-dd");
    }

    private Source bound(String reference)
    {
        if (!IDENT.matcher(reference).matches() && !QUALIFIED.matcher(reference).matches()) throw invalidContext();
        var matches = sources.stream().filter(s -> s.matches(reference)).toList();
        if (matches.size() != 1) {
            throw WorkspaceApiException.forbidden("GENIE_TABLE_FORBIDDEN", "无法从当前问数空间绑定的数据表中唯一确定该表，请重新选择");
        }
        return matches.getFirst();
    }

    private Context context(JsonNode input)
    {
        if (input == null) return new Context(null, "", "", null, List.of());
        if (!input.isObject() || input.has("from") != input.has("to")) throw invalidContext();
        input.fieldNames().forEachRemaining(key -> {
            if (!CONTEXT_KEYS.contains(key) || (!key.equals("groupBy") && !input.get(key).isTextual())) throw invalidContext();
        });
        Source source = input.has("table") ? bound(input.get("table").asText().toLowerCase(Locale.ROOT)) : null;
        String metric = input.path("metric").asText("");
        if (input.has("metric") && !METRICS.contains(metric)) throw invalidContext();
        String dateColumn = input.path("dateColumn").asText("").toLowerCase(Locale.ROOT);
        if (input.has("dateColumn") && !IDENT.matcher(dateColumn).matches()) throw invalidContext();
        var groups = new LinkedHashSet<String>();
        if (input.has("groupBy")) {
            if (!input.get("groupBy").isArray()) throw invalidContext();
            for (JsonNode key : input.get("groupBy")) {
                String col = key.isTextual() ? key.textValue().toLowerCase(Locale.ROOT) : "";
                if (!IDENT.matcher(col).matches() || !groups.add(col) || groups.size() > MAX_GROUPS) throw invalidContext();
            }
        }
        Dates dates = input.has("from") ? new Dates(day(input.get("from").asText()), day(input.get("to").asText())) : null;
        return new Context(source, metric, dateColumn, dates, List.copyOf(groups));
    }

    private static LocalDate day(String text)
    {
        if (!DAY.matcher(text).matches()) throw invalidContext();
        try {
            return LocalDate.parse(text);
        }
        catch (DateTimeParseException ignored) {
            throw invalidContext();
        }
    }

    private Dates dates(String question)
    {
        var explicit = DAY.matcher(question).results().map(m -> day(m.group())).toList();
        var periods = PERIOD.matcher(question);
        var relative = RELATIVE.matcher(question).results().toList();
        boolean range = periods.find();
        if (explicit.size() > 2 || relative.size() > 1
                || (!explicit.isEmpty() && (!relative.isEmpty() || range)) || (range && !relative.isEmpty())) throw invalidContext();
        if (explicit.size() == 2 && !DATE_RANGE.matcher(question).find()) throw invalidContext();
        if (!explicit.isEmpty()) return new Dates(explicit.getFirst(), explicit.getLast());
        if (range) {
            int days = periods.group(1).equals("七") ? 7 : Integer.parseInt(periods.group(1));
            if (periods.find()) throw invalidContext();
            return new Dates(today.minusDays(days), today.minusDays(1));
        }
        if (relative.isEmpty()) return null;
        if (relative.getFirst().group().startsWith("上")) return lastWeek();
        var value = today.minusDays(switch (relative.getFirst().group()) {
            case "今天" -> 0;
            case "前天" -> 2;
            default -> 1;
        });
        return new Dates(value, value);
    }

    private Dates lastWeek()
    {
        LocalDate sunday = today.minusDays(today.getDayOfWeek().getValue());
        return new Dates(sunday.minusDays(6), sunday);
    }

    Plan plan(String question, JsonNode rawContext, boolean configuredModel)
    {
        Context previous = context(rawContext);
        String text = question.toLowerCase(Locale.ROOT).strip();
        var qualified = QUALIFIED.matcher(text);
        var mentioned = new LinkedHashSet<Source>();
        while (qualified.find()) mentioned.add(bound(qualified.group()));
        text = qualified.replaceAll(" ");
        for (Source source : sources) {
            var token = Pattern.compile("(?<![a-z0-9_])" + Pattern.quote(source.table()) + "(?![a-z0-9_])").matcher(text);
            if (token.find()) mentioned.add(source);
        }
        if (mentioned.size() > 1) return clarify("请先选择本轮要分析的一张表。", mentioned);
        Source named = mentioned.isEmpty() ? null : mentioned.getFirst();
        if (named != null) text = text.replaceAll("(?<![a-z0-9_])" + Pattern.quote(named.table()) + "(?![a-z0-9_])", " ");

        Dates dates;
        try {
            dates = dates(text);
        }
        catch (WorkspaceApiException invalid) {
            return clarify("请确认一个有效日期或一段连续的起止日期。", sources);
        }
        boolean samePeriod = SAME_PERIOD.matcher(text).find();
        if (samePeriod && dates != null) return clarify("请确认是沿用上一轮日期还是使用新的日期。", sources);

        String withoutDates = DAY.matcher(DATE_RANGE.matcher(text).replaceAll(" ")).replaceAll(" ");
        withoutDates = RELATIVE.matcher(PERIOD.matcher(SAME_PERIOD.matcher(withoutDates).replaceAll(" ")).replaceAll(" ")).replaceAll(" ");

        var requestedGroups = new LinkedHashSet<String>();
        StringBuffer stripped = new StringBuffer();
        Matcher groupMatcher = GROUP_CLAUSE.matcher(withoutDates);
        while (groupMatcher.find()) {
            for (String part : groupMatcher.group(1).split("\\s*(?:,|、|和|与|及)\\s*")) {
                if (IDENT.matcher(part).matches()) requestedGroups.add(part);
            }
            groupMatcher.appendReplacement(stripped, " ");
        }
        groupMatcher.appendTail(stripped);
        if (requestedGroups.size() > MAX_GROUPS) {
            return clarify("最多支持同时按 " + MAX_GROUPS + " 个字段分组，请精简分组维度。", sources);
        }

        String intent = stripped.toString().replaceAll("[\\s，,？?。！!]", "");
        boolean overall = intent.contains("整体") || intent.contains("总体") || intent.contains("不分组");
        boolean countRequested = ROW_COUNT.matcher(intent).find();

        String remainder = intent
                .replaceAll("整体|总体|不分组|分组|统计|查询|查看|改成|换成|改为|换为|再看|看看|一下|帮我|请|那|再|按|各|和|与|及|的|呢|吧|共有|数量|有|共|表", "");
        boolean followUp = !countRequested && remainder.isEmpty()
                && (!requestedGroups.isEmpty() || overall || dates != null || samePeriod)
                && (named == null || named.equals(previous.source()));
        String metric = countRequested ? COUNT : (followUp ? previous.metric() : "");

        if (COUNT.equals(metric)) {
            String rest = ROW_COUNT.matcher(remainder).replaceAll("")
                    .replaceAll("分别|多少|如何|情况|怎样|是什么|是|看下|看|下|给我|展示|显示", "");
            if (!rest.isEmpty()) {
                return clarify("内置行数统计不支持该筛选或计算条件；如需复杂分析请配置大模型端点或直接编写 SQL。", sources);
            }
        }

        boolean open = metric.isEmpty() && configuredModel && OPEN_QUESTION.matcher(intent).find();
        if (metric.isEmpty() && !open) {
            return clarify("请说明要统计的表与口径（内置支持总行数及字段分组计数，复杂指标请先绑定大模型端点）。", sources);
        }

        boolean inherit = COUNT.equals(metric) && COUNT.equals(previous.metric())
                && (named == null || named.equals(previous.source()));
        Source source = named != null ? named : inherit ? previous.source() : null;
        if (source == null) {
            if (sources.size() != 1) return clarify("请从当前问数空间绑定的数据表中选择要分析的表。", sources);
            source = sources.getFirst();
        }
        if (open) return new Plan(new Context(source, "", "", null, List.of()), "", List.of());
        if (overall && !requestedGroups.isEmpty()) return clarify("请确认要看整体还是分组明细。", List.of(source));

        var groups = new LinkedHashSet<String>();
        if (inherit && !overall) groups.addAll(previous.groups());
        groups.addAll(requestedGroups);
        if (groups.size() > MAX_GROUPS) {
            return clarify("最多支持同时按 " + MAX_GROUPS + " 个字段分组，请精简分组维度。", List.of(source));
        }

        if (dates == null && (inherit || samePeriod)) dates = previous.dates();
        String dateColumn = inherit && !previous.dateColumn().isEmpty() ? previous.dateColumn() : "";
        if (samePeriod && dates == null) {
            var yesterday = today.minusDays(1);
            var current = new Context(source, metric, dateColumn, null, List.copyOf(groups));
            return new Plan(current, "上一轮未指定时间范围，要统计哪段时间的记录数？日期按上海时间计算。", List.of(
                    Map.of("label", "昨天", "question", current.question(new Dates(yesterday, yesterday))),
                    Map.of("label", "近 7 个完整自然日", "question", current.question(new Dates(today.minusDays(7), yesterday)))));
        }
        return new Plan(new Context(source, metric, dateColumn, dates, List.copyOf(groups)), "", List.of());
    }

    private Plan clarify(String message, Iterable<Source> options)
    {
        List<Map<String, String>> choices = new ArrayList<>();
        for (Source source : options) {
            choices.add(Map.of(
                    "label", source.name() + " · 总行数",
                    "question", "统计 " + source.name() + " 表总行数"));
            if (choices.size() == 6) break;
        }
        return new Plan(new Context(null, "", "", null, List.of()),
                choices.isEmpty() ? "当前问数空间没有绑定匹配的数据表，请先核对问数空间配置。" : message, choices);
    }

    /** Parse the entire model response. A valid-looking SQL fragment is not permission to query a different source. */
    static boolean safeModelSql(String sql, Source source)
    {
        if (!SqlSafetyGuard.isReadOnlySql(sql) || sql.contains("--") || sql.contains("/*")) return false;
        try {
            if (!(PARSER.createStatement(sql) instanceof Query query)) return false;
            return inspect(query, source) > 0;
        }
        catch (RuntimeException | StackOverflowError ignored) {
            return false;
        }
    }

    private static int inspect(Node node, Source source)
    {
        if (node instanceof Table table) {
            var parts = table.getName().getOriginalParts().stream().map(p -> p.getValue().toLowerCase(Locale.ROOT)).toList();
            if (table.getBranch().isPresent() || table.getQueryPeriod().isPresent()
                    || parts.stream().anyMatch(p -> !IDENT.matcher(p).matches())
                    || !source.name().equals(String.join(".", parts))) throw new IllegalArgumentException();
            return 1;
        }
        if (node instanceof Query query && (!query.getSessionProperties().isEmpty() || !query.getFunctions().isEmpty())) {
            throw new IllegalArgumentException();
        }
        if (node instanceof AllColumns || node instanceof TableFunctionInvocation || node instanceof Parameter) {
            throw new IllegalArgumentException();
        }
        if (node instanceof FunctionCall function && (function.getName().getParts().size() > 1 ||
                Set.of("reflect", "try_reflect", "java_method", "identifier").contains(function.getName().getSuffix().toLowerCase(Locale.ROOT)))) {
            throw new IllegalArgumentException();
        }
        int reads = 0;
        for (Node child : node.getChildren()) reads += inspect(child, source);
        return reads;
    }
}
