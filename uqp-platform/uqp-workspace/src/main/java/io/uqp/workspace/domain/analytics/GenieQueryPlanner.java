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
import java.util.regex.Pattern;

import static io.uqp.workspace.support.StoreSupport.str;

/** Stateless, caller-scoped planning. Nothing from a previous turn is SQL or a permission grant. */
final class GenieQueryPlanner
{
    private static final String RATE = "fingerprint_rate";
    private static final String COUNT = "count";
    private static final String RATE_SQL = "SUM(successes) * 100.0 / NULLIF(SUM(attempts), 0)";
    private static final Set<String> DIMENSIONS = Set.of("model", "os_build", "dt");
    private static final Set<String> METRICS = Set.of(RATE, COUNT);
    private static final Set<String> CONTEXT_KEYS = Set.of("table", "metric", "from", "to", "groupBy");
    private static final Set<String> NUMBER_TYPES = Set.of("bigint", "int", "decimal", "double");
    private static final Pattern IDENT = Pattern.compile("[a-z_][a-z0-9_]{0,127}");
    private static final Pattern QUALIFIED = Pattern.compile("(?<![a-z0-9_.])[a-z_][a-z0-9_]*(?:\\.[a-z_][a-z0-9_]*){1,2}(?![a-z0-9_.])");
    private static final Pattern DAY = Pattern.compile("(?<!\\d)\\d{4}-\\d{2}-\\d{2}(?!\\d)");
    private static final Pattern PERIOD = Pattern.compile("(?:最近|过去|近)([1-9][0-9]{0,2}|七)天");
    private static final Pattern FINGERPRINT = Pattern.compile("指纹(?:解锁|识别)?(?:的)?(?:成功)?率|fingerprint_rate");
    private static final Pattern ROW_COUNT = Pattern.compile("(?<![a-z_])count(?![a-z_])|总行数|行数|记录数|多少条(?:记录)?");
    private static final Pattern OPEN_QUESTION = Pattern.compile("趋势|均值|平均|金额|中位数|汇总|排行|最多|最少|最大|最小|总量|活跃|分布|同比|环比|top|median|average|sum|mean|trend");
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

        boolean fingerprint() { return table.contains("fingerprint"); }
    }

    private record Dates(LocalDate from, LocalDate to)
    {
        Dates
        {
            if (from.getYear() < 1 || to.isBefore(from)) throw invalidContext();
        }

        String phrase() { return from.equals(to) ? from.toString() : from + "至" + to; }
    }

    private record Context(Source source, String metric, Dates dates, List<String> groups)
    {
        Map<String, Object> view()
        {
            Map<String, Object> view = new LinkedHashMap<>();
            if (source != null) view.put("table", source.name());
            if (!metric.isEmpty()) view.put("metric", metric);
            if (dates != null) {
                view.put("from", dates.from().toString());
                view.put("to", dates.to().toString());
            }
            if (!groups.isEmpty() || !metric.isEmpty()) view.put("groupBy", groups);
            return view;
        }

        String question(Dates period)
        {
            StringBuilder question = new StringBuilder(period == null ? "" : period.phrase());
            question.append("统计 ").append(source.name()).append(" ");
            if (!groups.isEmpty()) {
                question.append("按").append(String.join("和", groups).replace("model", "机型")
                        .replace("os_build", "版本").replace("dt", "日期")).append("分组的");
            }
            else if (RATE.equals(metric)) question.append("整体");
            return question.append(RATE.equals(metric) ? "指纹解锁成功率" : "总行数").toString();
        }
    }

    record Plan(Context context, String clarification, List<Map<String, String>> choices)
    {
        Source source() { return context.source(); }
        boolean usesModel() { return clarification.isEmpty() && context.metric().isEmpty(); }
        String valueColumn() { return RATE.equals(context.metric()) ? "pct" : "total_rows"; }

        Map<String, Object> analysis()
        {
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("context", context.view());
            if (!choices.isEmpty()) info.put("choices", choices);
            if (!context.metric().isEmpty()) {
                info.put("formula", RATE.equals(context.metric()) ? RATE_SQL : "COUNT(*)");
                info.put("valueColumn", valueColumn());
            }
            return info;
        }

        boolean supportedBy(Map<String, String> columns)
        {
            if (columns.isEmpty() || !columns.keySet().containsAll(context.groups())) return false;
            if (context.dates() != null && !"date".equals(columns.get("dt"))) return false;
            if (!RATE.equals(context.metric())) return true;
            return source().fingerprint() && columns.containsKey("model")
                    && NUMBER_TYPES.contains(columns.getOrDefault("attempts", ""))
                    && NUMBER_TYPES.contains(columns.getOrDefault("successes", ""));
        }

        String sql()
        {
            if (usesModel() || !clarification.isEmpty()) throw new IllegalStateException("No built-in query");
            String keys = String.join(", ", context.groups());
            String expression = RATE.equals(context.metric()) ? RATE_SQL : "COUNT(*)";
            StringBuilder sql = new StringBuilder("SELECT ");
            if (!keys.isEmpty()) sql.append(keys).append(", ");
            sql.append(expression).append(" AS ").append(valueColumn()).append("\nFROM ").append(source().name());
            Dates dates = context.dates();
            if (dates != null) {
                sql.append("\nWHERE dt BETWEEN DATE '").append(dates.from()).append("' AND DATE '").append(dates.to()).append("'");
            }
            if (!keys.isEmpty()) {
                sql.append("\nGROUP BY ").append(keys).append("\nORDER BY ").append(valueColumn()).append(" DESC LIMIT 100");
            }
            return sql.toString();
        }
    }

    private final List<Source> sources;
    private final LocalDate today = LocalDate.now(ZoneId.of("Asia/Shanghai"));

    GenieQueryPlanner(Map<String, Object> space)
    {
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
        return WorkspaceApiException.badRequest("INVALID_GENIE_CONTEXT", "请核对上下文的表、指标、分组和起止日期，日期格式为 yyyy-MM-dd");
    }

    private Source bound(String reference)
    {
        if (!IDENT.matcher(reference).matches() && !QUALIFIED.matcher(reference).matches()) throw invalidContext();
        var matches = sources.stream().filter(s -> s.matches(reference)).toList();
        if (matches.size() != 1) {
            throw WorkspaceApiException.forbidden("GENIE_TABLE_FORBIDDEN", "该数据表未在当前空间唯一绑定，请重新选择");
        }
        return matches.getFirst();
    }

    private Context context(JsonNode input)
    {
        if (input == null) return new Context(null, "", null, List.of());
        if (!input.isObject() || input.has("from") != input.has("to")) throw invalidContext();
        input.fieldNames().forEachRemaining(key -> {
            if (!CONTEXT_KEYS.contains(key) || (!key.equals("groupBy") && !input.get(key).isTextual())) throw invalidContext();
        });
        Source source = input.has("table") ? bound(input.get("table").asText().toLowerCase(Locale.ROOT)) : null;
        String metric = input.path("metric").asText("");
        if (input.has("metric") && !METRICS.contains(metric)) throw invalidContext();
        var groups = new LinkedHashSet<String>();
        if (input.has("groupBy")) {
            if (!input.get("groupBy").isArray()) throw invalidContext();
            for (JsonNode key : input.get("groupBy")) {
                if (!DIMENSIONS.contains(key.asText("")) || !groups.add(key.asText())) throw invalidContext();
            }
        }
        Dates dates = input.has("from") ? new Dates(day(input.get("from").asText()), day(input.get("to").asText())) : null;
        return new Context(source, metric, dates, List.copyOf(groups));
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
        var relative = Pattern.compile("今天|昨天|昨日|前天").matcher(question).results().toList();
        boolean range = periods.find();
        if (explicit.size() > 2 || relative.size() > 1
                || (!explicit.isEmpty() && (!relative.isEmpty() || range)) || (range && !relative.isEmpty())) throw invalidContext();
        if (!explicit.isEmpty()) return new Dates(explicit.getFirst(), explicit.getLast());
        if (range) {
            int days = periods.group(1).equals("七") ? 7 : Integer.parseInt(periods.group(1));
            if (periods.find()) throw invalidContext();
            return new Dates(today.minusDays(days), today.minusDays(1));
        }
        if (relative.isEmpty()) return null;
        var value = today.minusDays(switch (relative.getFirst().group()) {
            case "今天" -> 0;
            case "前天" -> 2;
            default -> 1;
        });
        return new Dates(value, value);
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
        if (named != null) text = text.replace(named.table(), " ");
        Dates dates = dates(text);
        String intent = DAY.matcher(PERIOD.matcher(text).replaceAll("")).replaceAll("")
                .replaceAll("昨天|昨日|今天|前天|[\\s，,？?。！!]", "");
        boolean byModel = intent.contains("机型") || intent.contains("型号") || intent.contains("model");
        boolean byVersion = intent.contains("版本") || intent.contains("os_build");
        boolean byDate = intent.contains("按天") || intent.contains("每日") || intent.contains("按日") || intent.contains("每天");
        boolean overall = intent.contains("整体") || intent.contains("总体") || intent.contains("不分组");
        String remainder = intent.replaceAll("机型|型号|版本|os_build|model|按日期|每日|每天|按天|按日|系统|整体|总体|不分组|分组", "")
                .replaceAll("统计|查询|查看|改成|换成|再看|看看|一下|帮我|请|那|再|按|各|和|与|及|的|呢|吧|从|至|到|~", "");
        // Inherit only a genuine drill-down. A new business question must not reuse the previous rate.
        boolean followUp = remainder.isEmpty() && (byModel || byVersion || byDate || overall || dates != null)
                && (named == null || named.equals(previous.source()));
        String metric = FINGERPRINT.matcher(intent).find() ? RATE :
                ROW_COUNT.matcher(intent).find() ? COUNT : followUp ? previous.metric() : "";
        // Only understood words may be discarded. A device name or an unsupported time
        // expression must never become an all-device query or reuse a previous day.
        if (RATE.equals(metric) && !FINGERPRINT.matcher(remainder).replaceAll("")
                .replaceAll("折叠屏|折叠手机|分别|多少|如何|情况|怎样|是什么|是|看下|看|下|给我|展示|显示", "").isEmpty()) {
            return clarify("请明确日期和分组，当前指纹率暂不支持该筛选或比较条件。", sources);
        }
        if (metric.isEmpty() && (intent.contains("占比") || intent.contains("率"))) {
            return clarify("还不能确定这个比率的分子和分母，请选择明确的统计口径。", sources);
        }
        boolean open = metric.isEmpty() && configuredModel && OPEN_QUESTION.matcher(intent).find();
        if (metric.isEmpty() && !open) {
            return clarify("请说明要计算的指标和时间范围，当前问题还不能确定统计口径。", sources);
        }
        boolean inherit = followUp || (!metric.isEmpty() && metric.equals(previous.metric())
                && (named == null || named.equals(previous.source())));
        Source source = named != null ? named : inherit ? previous.source() : null;
        if (source == null) {
            var candidates = RATE.equals(metric) ? sources.stream().filter(Source::fingerprint).toList() : sources;
            if (candidates.size() != 1) return clarify("请指定当前空间中要分析的表。", candidates);
            source = candidates.getFirst();
        }
        // The model can serve other business domains. Do not assert that its result used
        // the device-specific dt, model or os_build columns unless a built-in plan owns them.
        if (open) return new Plan(new Context(source, "", null, List.of()), "", List.of());
        if (RATE.equals(metric) && !source.fingerprint()) return clarify("所选表未绑定指纹解锁指标，请核对数据来源。", sources);
        if (COUNT.equals(metric) && !ROW_COUNT.matcher(remainder).replaceAll("").replaceAll("共有|数量|多少|是|有|共|表", "").isEmpty()) {
            return clarify("请明确要统计的表和行数口径。", sources);
        }

        var groups = new LinkedHashSet<String>();
        if (inherit && !overall) groups.addAll(previous.groups());
        if (byModel) groups.add("model");
        if (byVersion) groups.add("os_build");
        if (byDate) groups.add("dt");
        if (RATE.equals(metric) && groups.isEmpty() && !overall) groups.add("model");
        if (dates == null && inherit) dates = previous.dates();
        Context current = new Context(source, metric, dates, List.copyOf(groups));
        if (RATE.equals(metric) && dates == null) {
            var yesterday = today.minusDays(1);
            return new Plan(current, "要看哪段时间的指纹解锁成功率？日期按上海时间计算。", List.of(
                    Map.of("label", "昨天", "question", current.question(new Dates(yesterday, yesterday))),
                    Map.of("label", "近 7 个完整自然日", "question", current.question(new Dates(today.minusDays(7), yesterday)))));
        }
        return new Plan(current, "", List.of());
    }

    private Plan clarify(String message, Iterable<Source> options)
    {
        List<Map<String, String>> choices = new ArrayList<>();
        for (Source source : options) {
            if (choices.size() >= 6) break;
            if (source.fingerprint()) {
                choices.add(Map.of("label", source.table() + " · 昨天各机型指纹成功率",
                        "question", "昨天 " + source.name() + " 各机型的指纹解锁成功率是多少？"));
            }
            choices.add(Map.of("label", source.table() + " · 总行数", "question", "统计 " + source.name() + " 的总行数"));
        }
        return new Plan(new Context(null, "", null, List.of()),
                choices.isEmpty() ? "当前空间没有匹配的已绑定表，请先核对空间配置。" : message, choices);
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
