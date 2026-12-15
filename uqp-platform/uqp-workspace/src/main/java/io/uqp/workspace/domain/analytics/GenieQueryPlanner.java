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
    private static final String ACTIVATIONS = "activations";
    private static final String TOP = "top_apps";
    private static final String APR = "apr";
    private static final String RATE_SQL = "SUM(successes) * 100.0 / NULLIF(SUM(attempts), 0)";
    private static final String APR_SQL = "ROUND(100e0 * COUNT(DISTINCT IF(crashes + anrs > 0, device_key)) / NULLIF(COUNT(DISTINCT device_key), 0), 2)";
    private static final String OPPO_FILTER = "LOWER(model) LIKE 'oppo %'";
    private static final Set<String> DIMENSIONS = Set.of("model", "os_build", "dt", "app");
    private static final Set<String> METRICS = Set.of(RATE, COUNT, ACTIVATIONS, TOP, APR);
    private static final Set<String> CONTEXT_KEYS = Set.of("table", "metric", "from", "to", "groupBy", "brand");
    private static final Set<String> NUMBER_TYPES = Set.of("bigint", "int", "integer", "decimal", "double");
    private static final Set<String> TEXT_TYPES = Set.of("string", "varchar");
    private static final Pattern IDENT = Pattern.compile("[a-z_][a-z0-9_]{0,127}");
    private static final Pattern QUALIFIED = Pattern.compile("(?<![a-z0-9_.])[a-z_][a-z0-9_]*(?:\\.[a-z_][a-z0-9_]*){1,2}(?![a-z0-9_.])");
    private static final Pattern DAY = Pattern.compile("(?<!\\d)\\d{4}-\\d{2}-\\d{2}(?!\\d)");
    private static final Pattern PERIOD = Pattern.compile("(?:最近|过去|近)\\s*([1-9][0-9]{0,2}|七)\\s*(?:天|个完整自然日)");
    private static final Pattern DATE_RANGE = Pattern.compile("(?:从\\s*)?" + DAY.pattern() + "\\s*(?:至|到|~|～|—|–|-)\\s*" + DAY.pattern());
    private static final Pattern RELATIVE = Pattern.compile("今天|昨天|昨日|前天|上周|上星期|上个完整自然周");
    private static final Pattern SAME_PERIOD = Pattern.compile("同一时间段|同一时段|相同时间段|同一日期范围|相同日期范围");
    private static final Pattern FINGERPRINT = Pattern.compile("指纹(?:解锁|识别)?(?:的)?(?:成功)?率|fingerprint_rate");
    private static final Pattern ACTIVATION = Pattern.compile("激活(?:设备数|台数|数量|量|数)|activations");
    private static final Pattern STABILITY = Pattern.compile("apr|异常设备占比|受影响设备占比");
    private static final Pattern RANKING = Pattern.compile("top|前[0-9一二三四五六七八九十]|排行|排名");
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

        boolean weekly() { return table.equals("app_weekly"); }

        String dateColumn() { return weekly() ? "week_end" : "dt"; }

        boolean supports(String metric)
        {
            return switch (metric) {
                case RATE -> fingerprint();
                case ACTIVATIONS -> table.equals("device_activation");
                case TOP, APR -> weekly();
                default -> true;
            };
        }

        boolean supportsGroups(String metric, List<String> groups)
        {
            return switch (metric) {
                case ACTIVATIONS -> Set.of("model", "dt").containsAll(groups);
                case TOP -> groups.equals(List.of("app"));
                case APR -> Set.of("os_build", "app").containsAll(groups);
                default -> weekly() ? Set.of("os_build", "app").containsAll(groups) : !groups.contains("app");
            };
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

    private record Context(Source source, String metric, Dates dates, List<String> groups, boolean oppo)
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
            if (oppo) view.put("brand", "oppo");
            return view;
        }

        String label()
        {
            return switch (metric) {
                case RATE -> "指纹解锁成功率";
                case ACTIVATIONS -> (oppo ? "OPPO " : "") + "最新上市产品的激活量";
                case TOP -> "Top 5 应用";
                case APR -> "APR 稳定性";
                default -> "总行数";
            };
        }

        String question(Dates period)
        {
            StringBuilder question = new StringBuilder(period == null ? "" : period.phrase());
            question.append("统计 ").append(source.name()).append(" ");
            if (!groups.isEmpty()) {
                question.append("按").append(String.join("和", groups).replace("model", "机型")
                        .replace("os_build", "版本").replace("dt", "日期").replace("app", "应用")).append("分组的");
            }
            else if (!COUNT.equals(metric)) question.append("整体");
            return question.append(label()).toString();
        }
    }

    record Plan(Context context, String clarification, List<Map<String, String>> choices)
    {
        Source source() { return context.source(); }
        boolean usesModel() { return clarification.isEmpty() && context.metric().isEmpty(); }
        boolean controlledAggregate() { return clarification.isEmpty() && METRICS.contains(context.metric()); }
        String valueColumn()
        {
            return switch (context.metric()) {
                case RATE -> "pct";
                case ACTIVATIONS -> "activated";
                case TOP -> "active";
                case APR -> "affected_pct";
                default -> "total_rows";
            };
        }

        private String expression()
        {
            return switch (context.metric()) {
                case RATE -> RATE_SQL;
                case ACTIVATIONS, TOP -> "COUNT(DISTINCT device_key)";
                case APR -> APR_SQL;
                default -> "COUNT(*)";
            };
        }

        Map<String, Object> analysis()
        {
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("context", context.view());
            if (!choices.isEmpty()) info.put("choices", choices);
            if (!context.metric().isEmpty()) {
                info.put("formula", expression());
                info.put("valueColumn", valueColumn());
            }
            return info;
        }

        boolean supportedBy(Map<String, String> columns)
        {
            if (columns.isEmpty() || !columns.keySet().containsAll(context.groups())) return false;
            if (context.dates() != null && !"date".equals(columns.get(source().dateColumn()))) return false;
            if (!source().supports(context.metric())) return false;
            return switch (context.metric()) {
                case RATE -> columns.containsKey("model")
                        && NUMBER_TYPES.contains(columns.getOrDefault("attempts", ""))
                        && NUMBER_TYPES.contains(columns.getOrDefault("successes", ""));
                case ACTIVATIONS -> columns.containsKey("device_key") && "date".equals(columns.get("launch_date"))
                        && TEXT_TYPES.contains(columns.getOrDefault("model", ""));
                case TOP -> columns.containsKey("device_key") && TEXT_TYPES.contains(columns.getOrDefault("app", ""));
                case APR -> columns.containsKey("device_key")
                        && NUMBER_TYPES.contains(columns.getOrDefault("crashes", ""))
                        && NUMBER_TYPES.contains(columns.getOrDefault("anrs", ""));
                default -> true;
            };
        }

        String sql()
        {
            if (usesModel() || !clarification.isEmpty()) throw new IllegalStateException("No built-in query");
            String keys = String.join(", ", context.groups());
            StringBuilder sql = new StringBuilder("SELECT ");
            if (!keys.isEmpty()) sql.append(keys).append(", ");
            sql.append(expression()).append(" AS ").append(valueColumn()).append("\nFROM ").append(source().name());
            Dates dates = context.dates();
            if (dates != null) {
                sql.append("\nWHERE ");
                if (ACTIVATIONS.equals(context.metric())) {
                    sql.append("launch_date = (SELECT MAX(launch_date) FROM ").append(source().name());
                    if (context.oppo()) sql.append(" WHERE ").append(OPPO_FILTER);
                    sql.append(") AND ");
                    if (context.oppo()) sql.append(OPPO_FILTER).append(" AND ");
                }
                sql.append(source().dateColumn()).append(" BETWEEN DATE '").append(dates.from()).append("' AND DATE '").append(dates.to()).append("'");
            }
            if (!keys.isEmpty()) {
                sql.append("\nGROUP BY ").append(keys).append("\nORDER BY ");
                sql.append(switch (context.metric()) {
                    case ACTIVATIONS -> "activated DESC, " + keys + " LIMIT 100";
                    case TOP -> "active DESC, app LIMIT 5";
                    case APR -> keys + " LIMIT 100";
                    default -> valueColumn() + " DESC LIMIT 100";
                });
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
        return WorkspaceApiException.badRequest("INVALID_GENIE_CONTEXT", "请核对上下文的表、指标、分组和起止日期，日期格式为 yyyy-MM-dd");
    }

    private Source bound(String reference)
    {
        if (!IDENT.matcher(reference).matches() && !QUALIFIED.matcher(reference).matches()) throw invalidContext();
        var matches = sources.stream().filter(s -> s.matches(reference)).toList();
        if (matches.size() != 1) {
            throw WorkspaceApiException.forbidden("GENIE_TABLE_FORBIDDEN", "无法从当前专家绑定的数据表中唯一确定该表，请重新选择");
        }
        return matches.getFirst();
    }

    private Context context(JsonNode input)
    {
        if (input == null) return new Context(null, "", null, List.of(), false);
        if (!input.isObject() || input.has("from") != input.has("to")) throw invalidContext();
        input.fieldNames().forEachRemaining(key -> {
            if (!CONTEXT_KEYS.contains(key) || (!key.equals("groupBy") && !input.get(key).isTextual())) throw invalidContext();
        });
        Source source = input.has("table") ? bound(input.get("table").asText().toLowerCase(Locale.ROOT)) : null;
        String metric = input.path("metric").asText("");
        if (input.has("metric") && !METRICS.contains(metric)) throw invalidContext();
        if (input.has("brand") && (!ACTIVATIONS.equals(metric) || !"oppo".equals(input.get("brand").textValue()))) throw invalidContext();
        var groups = new LinkedHashSet<String>();
        if (input.has("groupBy")) {
            if (!input.get("groupBy").isArray()) throw invalidContext();
            for (JsonNode key : input.get("groupBy")) {
                if (!DIMENSIONS.contains(key.asText("")) || !groups.add(key.asText())) throw invalidContext();
            }
        }
        Dates dates = input.has("from") ? new Dates(day(input.get("from").asText()), day(input.get("to").asText())) : null;
        var dimensions = List.copyOf(groups);
        if (source != null && (!source.supports(metric) || !source.supportsGroups(metric, dimensions))) throw invalidContext();
        return new Context(source, metric, dates, dimensions, input.has("brand"));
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
        if (named != null) text = text.replace(named.table(), " ");
        Dates dates;
        try {
            dates = dates(text);
        }
        catch (WorkspaceApiException invalid) {
            return clarify("请确认一个有效日期或一段连续的起止日期。", sources);
        }
        boolean samePeriod = SAME_PERIOD.matcher(text).find();
        if (samePeriod && dates != null) return clarify("请确认是沿用上一轮日期还是使用新的日期。", sources);
        String intent = DAY.matcher(DATE_RANGE.matcher(text).replaceAll("")).replaceAll("");
        intent = RELATIVE.matcher(PERIOD.matcher(SAME_PERIOD.matcher(intent).replaceAll("")).replaceAll("")).replaceAll("")
                .replaceAll("[\\s，,？?。！!]", "").replace("top_apps", "top5应用");
        boolean byModel = intent.contains("机型") || intent.contains("型号") || intent.contains("model");
        boolean byVersion = intent.contains("版本") || intent.contains("os_build");
        boolean byDate = intent.matches(".*(?:按天|每日|按日|每天|和日期|与日期).*");
        boolean byApp = intent.contains("应用") || intent.contains("app");
        boolean overall = intent.contains("整体") || intent.contains("总体") || intent.contains("不分组");
        boolean ranked = RANKING.matcher(intent).find();

        var requested = new ArrayList<String>();
        if (FINGERPRINT.matcher(intent).find()) requested.add(RATE);
        if (ROW_COUNT.matcher(intent).find()) requested.add(COUNT);
        if (ACTIVATION.matcher(intent).find()) requested.add(ACTIVATIONS);
        if (STABILITY.matcher(intent).find()) requested.add(APR);
        if (ranked && byApp) requested.add(TOP);
        if (requested.size() > 1) return clarify("一次只能查询一个指标，请选择本轮的统计口径。", sources);
        if (ranked && !requested.contains(TOP)) return clarify("当前排行仅支持按活跃设备数统计应用 Top 5。", sources);

        // Leave any unrecognized product, app, version, time, top-N or comparison in the
        // remainder. A partially understood question must not silently widen the query.
        String remainder = intent.replaceAll("机型|型号|系统版本|版本|os_build|model|按日期|和日期|与日期|每日|每天|按天|按日|整体|总体|不分组|分组|应用|apps?", "")
                .replaceAll("统计|查询|查看|改成|换成|改为|换为|再看|看看|一下|帮我|请|那|再|按|各|和|与|及|的|呢|吧", "");
        boolean followUp = requested.isEmpty() && remainder.isEmpty()
                && (byModel || byVersion || byDate || byApp || overall || dates != null || samePeriod)
                && (named == null || named.equals(previous.source()));
        String metric = requested.isEmpty() ? (followUp ? previous.metric() : "") : requested.getFirst();
        if (!metric.isEmpty() && !understood(metric, remainder)) {
            return clarify(TOP.equals(metric) ? "当前只支持按去重活跃设备数统计 Top 5 应用，不支持该筛选或排名口径。"
                    : "当前指标暂不支持该筛选或比较条件，请核对日期和分组。", sources);
        }
        if (metric.isEmpty() && (intent.contains("占比") || intent.contains("率") || intent.contains("激活") || byApp)) {
            return clarify("请明确本轮的统计指标及筛选条件。", sources);
        }
        boolean open = metric.isEmpty() && configuredModel && OPEN_QUESTION.matcher(intent).find();
        if (metric.isEmpty() && !open) {
            return clarify("请说明要计算的指标和时间范围，当前问题还不能确定统计口径。", sources);
        }
        boolean inherit = !metric.isEmpty() && metric.equals(previous.metric()) && (named == null || named.equals(previous.source()));
        Source source = named != null ? named : inherit ? previous.source() : null;
        if (source == null) {
            var candidates = sources.stream().filter(s -> s.supports(metric)).toList();
            if (candidates.size() != 1) return clarify("请从当前专家绑定的数据表中选择要分析的表。", candidates.isEmpty() ? sources : candidates);
            source = candidates.getFirst();
        }
        if (open) return new Plan(new Context(source, "", null, List.of(), false), "", List.of());
        if (!source.supports(metric)) return clarify("所选表不支持此指标，请核对数据来源。", sources);
        if (overall && (byModel || byVersion || byDate || byApp)) return clarify("请确认要看整体还是分组明细。", List.of(source));

        var groups = new LinkedHashSet<String>();
        if (inherit && !overall) groups.addAll(previous.groups());
        if (byModel) groups.add("model");
        if (byVersion) groups.add("os_build");
        if (byDate) groups.add("dt");
        if (byApp) groups.add("app");
        if (groups.isEmpty() && !overall && !(followUp && previous.groups().isEmpty())) {
            switch (metric) {
                case RATE, ACTIVATIONS -> groups.add("model");
                case TOP -> groups.add("app");
                case APR -> groups.add("os_build");
            }
        }
        if (!source.supportsGroups(metric, List.copyOf(groups))) {
            return clarify("当前指标不支持该分组，请重新选择分组维度。", List.of(source));
        }
        if (dates == null && (inherit || samePeriod)) dates = previous.dates();
        boolean oppo = ACTIVATIONS.equals(metric) && (intent.contains("oppo") || (inherit && previous.oppo()));
        Context current = new Context(source, metric, dates, List.copyOf(groups), oppo);
        if ((!COUNT.equals(metric) || samePeriod) && dates == null) {
            var yesterday = today.minusDays(1);
            boolean weekly = source.weekly();
            return new Plan(current, "要看哪段时间的" + current.label() + "？日期按上海时间计算。", List.of(
                    Map.of("label", weekly ? "上周" : "昨天", "question", current.question(weekly ? lastWeek() : new Dates(yesterday, yesterday))),
                    Map.of("label", "近 7 个完整自然日", "question", current.question(new Dates(today.minusDays(7), yesterday)))));
        }
        return new Plan(current, "", List.of());
    }

    private static boolean understood(String metric, String text)
    {
        String rest = switch (metric) {
            case RATE -> FINGERPRINT.matcher(text).replaceAll("").replaceAll("折叠屏|折叠手机", "");
            case COUNT -> ROW_COUNT.matcher(text).replaceAll("").replaceAll("共有|数量|有|共|表", "");
            case ACTIVATIONS -> ACTIVATION.matcher(text).replaceAll("").replaceAll("oppo|最新上市|最新|产品|新品|手机|批次", "");
            case TOP -> text.replaceAll("top(?:5|五)?|前(?:5|五)(?:名|个)?|排行榜|排行|排名|活跃设备数|去重|使用情况|使用|有哪些", "");
            case APR -> STABILITY.matcher(text).replaceAll("").replace("稳定性", "");
            default -> text;
        };
        return rest.replaceAll("分别|多少|如何|情况|怎样|是什么|是|看下|看|下|给我|展示|显示", "").isEmpty();
    }

    private Plan clarify(String message, Iterable<Source> options)
    {
        List<Map<String, String>> choices = new ArrayList<>();
        outer:
        for (Source source : options) {
            for (String metric : List.of(ACTIVATIONS, RATE, TOP, APR, COUNT)) {
                if (!source.supports(metric)) continue;
                var context = new Context(source, metric, null, List.of(), false);
                String when = COUNT.equals(metric) ? "" : source.weekly() ? "上周" : "昨天";
                choices.add(Map.of("label", source.name() + " · " + when + context.label(),
                        "question", when + " " + source.name() + " " + context.label()));
                if (choices.size() == 6) break outer;
            }
        }
        return new Plan(new Context(null, "", null, List.of(), false),
                choices.isEmpty() ? "当前专家没有绑定匹配的数据表，请先核对专家配置。" : message, choices);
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
