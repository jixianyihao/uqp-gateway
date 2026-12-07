package io.uqp.console.tenant;

import com.fasterxml.jackson.databind.JsonNode;
import io.airlift.units.DataSize;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import io.uqp.console.validation.Validation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Trino's own resource groups as a whole-cluster backstop: one fixed tree per cluster {@code environment},
 * {@code global} with the parts analytic, serving and other. Selectors on the {@code uqp.wl} client tag the gateways
 * set send ETL, AGENT and ADHOC to analytic, SERVING to serving and everything else to other. Tenants never appear
 * here. Memory is written as an absolute size because Trino does not apply a changed percentage to a group in use.
 */
public final class TrinoBackstop
{
    public static final String ENVIRONMENT_REGEX = "^[a-z0-9][_a-z0-9]*$";
    /** Trino's node.environment (airlift NodeConfig). */
    public static final Pattern ENVIRONMENT = Pattern.compile(ENVIRONMENT_REGEX);
    public static final int MAX_CONCURRENCY = 100_000;
    public static final int MAX_QUEUED = 1_000_000;
    public static final int MAX_MEMORY_MB = 1_073_741_824;
    public static final int MAX_WEIGHT = 1_000;

    /** Selector priority per workload; the catch-all selector of {@code other} has priority 1. */
    private static final Map<String, Long> SELECTOR_PRIORITY = Map.of("ETL", 50L, "AGENT", 40L, "ADHOC", 30L, "SERVING", 20L);
    private static final long CATCH_ALL_PRIORITY = 1;

    /** The fixed tree. A part with workloads is chosen by {@code uqp.wl=<workload>}; {@code other} takes the rest. */
    public enum Part
    {
        GLOBAL("global", List.of(), "整个 Trino Engine", 80, 16, 100, 0),
        ANALYTIC("analytic", List.of("ETL", "AGENT", "ADHOC"), "分析（调度作业、智能体、人工查询）", 60, 12, 60, 3),
        SERVING("serving", List.of("SERVING"), "在线服务", 30, 6, 20, 2),
        OTHER("other", List.of(), "其他", 10, 2, 10, 1);

        private final String id;
        private final List<String> workloads;
        private final String label;
        private final int suggestedMemoryPercent;
        private final int suggestedConcurrency;
        private final int suggestedQueued;
        private final int suggestedWeight;

        Part(String id, List<String> workloads, String label, int suggestedMemoryPercent, int suggestedConcurrency, int suggestedQueued, int suggestedWeight)
        {
            this.id = id;
            this.workloads = workloads;
            this.label = label;
            this.suggestedMemoryPercent = suggestedMemoryPercent;
            this.suggestedConcurrency = suggestedConcurrency;
            this.suggestedQueued = suggestedQueued;
            this.suggestedWeight = suggestedWeight;
        }

        public String id()
        {
            return id;
        }

        public List<String> workloads()
        {
            return workloads;
        }

        public String label()
        {
            return label;
        }

        public boolean isRoot()
        {
            return this == GLOBAL;
        }

        public static Part of(String id)
        {
            for (Part p : values()) {
                if (p.id.equals(id)) {
                    return p;
                }
            }
            return null;
        }
    }

    /** The numbers of one part; the root has no weight. */
    public record Numbers(int maxConcurrency, int maxQueued, int memoryMb, Integer weight) {}

    /** One cluster's backstop as stored in uqp_trino_backstop. */
    public record Cluster(String cluster, String environment, Map<Part, Numbers> parts)
    {
        public Cluster
        {
            parts = Map.copyOf(parts);
        }
    }

    /** A row of Trino's resource_groups as the console writes it; parent is the parent's name, null for the root. */
    public record Group(String name, String parent, String softMemoryLimit, int maxQueued, int hardConcurrencyLimit, String schedulingPolicy, Integer schedulingWeight) {}

    /** A row of Trino's selectors as the console writes it; clientTags is JSON text, null for the catch-all. */
    public record Selector(String group, long priority, String clientTags) {}

    /** What Trino should load for one environment. */
    public record Tree(String environment, List<Group> groups, List<Selector> selectors)
    {
        public Tree
        {
            groups = List.copyOf(groups);
            selectors = List.copyOf(selectors);
        }
    }

    private TrinoBackstop() {}

    /** The tree for a cluster's numbers: the root weighted (its parts all carry a weight), parts fair. */
    public static Tree tree(Cluster c)
    {
        List<Group> groups = new ArrayList<>();
        List<Selector> selectors = new ArrayList<>();
        for (Part part : Part.values()) {
            Numbers n = c.parts().get(part);
            if (n == null) {
                throw new IllegalArgumentException("missing part " + part.id());
            }
            if (part.isRoot()) {
                groups.add(new Group(part.id(), null, n.memoryMb() + "MB", n.maxQueued(), n.maxConcurrency(), "weighted", null));
                continue;
            }
            groups.add(new Group(part.id(), Part.GLOBAL.id(), n.memoryMb() + "MB", n.maxQueued(), n.maxConcurrency(), "fair", n.weight()));
            if (part.workloads().isEmpty()) {
                selectors.add(new Selector(part.id(), CATCH_ALL_PRIORITY, null));
            }
            for (String workload : part.workloads()) {
                selectors.add(new Selector(part.id(), SELECTOR_PRIORITY.get(workload), Json.write(List.of("uqp.wl=" + workload))));
            }
        }
        return new Tree(c.environment(), groups, selectors);
    }

    /**
     * Suggested numbers for a cluster with the given memory for queries (MB): global 80%, analytic 60%, serving 30%
     * and other 10% of it, with the concurrency, queue and weights of the local deployment's tree.
     */
    public static Map<Part, Numbers> suggested(int clusterMemoryMb)
    {
        Map<Part, Numbers> m = new EnumMap<>(Part.class);
        for (Part p : Part.values()) {
            int memory = Math.max(1, (int) ((long) clusterMemoryMb * p.suggestedMemoryPercent / 100));
            m.put(p, new Numbers(p.suggestedConcurrency, p.suggestedQueued, memory, p.isRoot() ? null : p.suggestedWeight));
        }
        return m;
    }

    // ---------------------------------------------------------------- API input

    private record RootPartInput(
            @NotNull(message = "整个 Trino Engine 的同时最多不能为空")
            @Min(value = 1, message = "整个 Trino Engine 的同时最多不能小于 1")
            @Max(value = MAX_CONCURRENCY, message = "整个 Trino Engine 的同时最多不能大于 " + MAX_CONCURRENCY)
            Integer maxConcurrency,
            @NotNull(message = "整个 Trino Engine 的排队最多不能为空")
            @Min(value = 0, message = "整个 Trino Engine 的排队最多不能小于 0")
            @Max(value = MAX_QUEUED, message = "整个 Trino Engine 的排队最多不能大于 " + MAX_QUEUED)
            Integer maxQueued,
            @NotNull(message = "整个 Trino Engine 的内存（MB）不能为空")
            @Min(value = 1, message = "整个 Trino Engine 的内存（MB）不能小于 1")
            @Max(value = MAX_MEMORY_MB, message = "整个 Trino Engine 的内存（MB）不能大于 " + MAX_MEMORY_MB)
            Integer memoryMb)
    {
        Numbers toNumbers()
        {
            return new Numbers(maxConcurrency, maxQueued, memoryMb, null);
        }
    }

    private record ChildPartInput(
            @NotNull(message = "同时最多不能为空")
            @Min(value = 0, message = "同时最多不能小于 0")
            @Max(value = MAX_CONCURRENCY, message = "同时最多不能大于 " + MAX_CONCURRENCY)
            Integer maxConcurrency,
            @NotNull(message = "排队最多不能为空")
            @Min(value = 0, message = "排队最多不能小于 0")
            @Max(value = MAX_QUEUED, message = "排队最多不能大于 " + MAX_QUEUED)
            Integer maxQueued,
            @NotNull(message = "内存（MB）不能为空")
            @Min(value = 1, message = "内存（MB）不能小于 1")
            @Max(value = MAX_MEMORY_MB, message = "内存（MB）不能大于 " + MAX_MEMORY_MB)
            Integer memoryMb,
            @NotNull(message = "权重不能为空")
            @Min(value = 1, message = "权重不能小于 1")
            @Max(value = MAX_WEIGHT, message = "权重不能大于 " + MAX_WEIGHT)
            Integer weight)
    {
        Numbers toNumbers()
        {
            return new Numbers(maxConcurrency, maxQueued, memoryMb, weight);
        }
    }

    private record PartsInput(
            @NotNull(message = "整个 Trino Engine 这一层还没填") @Valid RootPartInput global,
            @NotNull(message = "分析（调度作业、智能体、人工查询）这一层还没填") @Valid ChildPartInput analytic,
            @NotNull(message = "在线服务这一层还没填") @Valid ChildPartInput serving,
            @NotNull(message = "其他这一层还没填") @Valid ChildPartInput other) {}

    private record EnvironmentInput(
            @NotBlank(message = "environment 不能为空")
            @Size(max = 128, message = "environment 最多 128 个字符")
            @jakarta.validation.constraints.Pattern(
                    regexp = ENVIRONMENT_REGEX,
                    message = "environment 要和这个 Trino Engine node.properties 里的 node.environment 一样：小写字母、数字和下划线，以字母或数字开头")
            String environment) {}

    /** The cluster's numbers from {@code {global: {maxConcurrency, maxQueued, memoryMb}, analytic: {..., weight}, ...}}. */
    public static Map<Part, Numbers> parseParts(JsonNode parts)
    {
        if (parts == null || !parts.isObject()) {
            throw ApiException.invalid("parts", "请填每一层的数值：整个 Trino Engine，以及分析、在线服务、其他");
        }
        Set<String> known = new HashSet<>();
        for (Part p : Part.values()) {
            known.add(p.id());
        }
        parts.fieldNames().forEachRemaining(name -> {
            if (!known.contains(name)) {
                throw ApiException.invalid("parts." + name, "没有 " + name + " 这一层；只能是 global、analytic、serving、other");
            }
        });
        PartsInput in = Validation.bind(parts, PartsInput.class, "parts");
        Map<Part, Numbers> out = new EnumMap<>(Part.class);
        out.put(Part.GLOBAL, in.global().toNumbers());
        out.put(Part.ANALYTIC, in.analytic().toNumbers());
        out.put(Part.SERVING, in.serving().toNumbers());
        out.put(Part.OTHER, in.other().toNumbers());
        return out;
    }

    public static String parseEnvironment(String value)
    {
        return Validation.validate(new EnvironmentInput(value == null ? null : value.trim())).environment();
    }

    // ---------------------------------------------------------------- a tree already in Trino's database

    /** A row of Trino's resource_groups as read: id, name, parent id, memory text, queue, concurrency, weight. */
    public record ExistingGroup(long id, String name, Long parent, String softMemoryLimit, int maxQueued, int hardConcurrencyLimit, Integer schedulingWeight) {}

    /**
     * The numbers of a tree already in Trino's database (for example the one the deployment seeds), when it has the
     * fixed shape and absolute memory sizes; empty otherwise.
     */
    public static Optional<Map<Part, Numbers>> numbersOf(List<ExistingGroup> groups)
    {
        List<ExistingGroup> roots = groups.stream().filter(g -> g.parent() == null).toList();
        if (roots.size() != 1 || !Part.GLOBAL.id().equals(roots.getFirst().name())) {
            return Optional.empty();
        }
        ExistingGroup root = roots.getFirst();
        Map<String, ExistingGroup> children = new HashMap<>();
        for (ExistingGroup g : groups) {
            if (g.parent() != null && (!g.parent().equals(root.id()) || children.put(g.name(), g) != null)) {
                return Optional.empty();
            }
        }
        Map<Part, Numbers> out = new EnumMap<>(Part.class);
        for (Part p : Part.values()) {
            ExistingGroup g = p.isRoot() ? root : children.remove(p.id());
            OptionalInt memory = g == null ? OptionalInt.empty() : memoryMb(g.softMemoryLimit());
            if (g == null || memory.isEmpty() || (!p.isRoot() && (g.schedulingWeight() == null || g.schedulingWeight() < 1))) {
                return Optional.empty();
            }
            out.put(p, new Numbers(g.hardConcurrencyLimit(), g.maxQueued(), memory.getAsInt(), p.isRoot() ? null : g.schedulingWeight()));
        }
        return children.isEmpty() ? Optional.of(out) : Optional.empty();
    }

    private static final long BYTES_PER_MB = DataSize.Unit.MEGABYTE.inBytes();

    /** An absolute size such as {@code 560MB} or {@code 2GB} in whole MB; empty for a percentage or anything else. */
    static OptionalInt memoryMb(String value)
    {
        Optional<DataSize> size = dataSize(value);
        if (size.isEmpty() || size.get().toBytes() % BYTES_PER_MB != 0) {
            return OptionalInt.empty();
        }
        long mb = size.get().toBytes() / BYTES_PER_MB;
        return mb >= 1 && mb <= MAX_MEMORY_MB ? OptionalInt.of((int) mb) : OptionalInt.empty();
    }

    // ---------------------------------------------------------------- Trino's own rules

    /** ResourceGroupSpec's pattern, as Trino writes it. */
    private static final Pattern PERCENT = Pattern.compile("(\\d{1,3}(:?\\.\\d+)?)%");
    private static final Set<String> POLICIES = Set.of("FAIR", "WEIGHTED", "WEIGHTED_FAIR", "QUERY_PRIORITY");
    private static final Pattern VARIABLE = Pattern.compile("\\$\\{([a-zA-Z][a-zA-Z0-9]*)\\}");

    /**
     * Problems Trino 484 would find when it loads this tree (DbResourceGroupConfigurationManager,
     * ResourceGroupSpec, AbstractResourceConfigurationManager, ManagerSpec), in plain words. With any problem
     * Trino keeps its old configuration and, an hour later, fails every new query, so nothing is written.
     */
    public static List<String> problems(Tree tree)
    {
        List<String> out = new ArrayList<>();
        if (tree.environment() == null || !ENVIRONMENT.matcher(tree.environment()).matches()) {
            out.add("environment 写法不对：只能用小写字母、数字和下划线，以字母或数字开头");
        }
        Map<String, Group> byName = new LinkedHashMap<>();
        Map<String, List<Group>> children = new HashMap<>();
        Set<String> roots = new HashSet<>();
        for (Group g : tree.groups()) {
            String path = g.parent() == null ? g.name() : g.parent() + "." + g.name();
            if (byName.put(path, g) != null) {
                out.add(g.parent() == null ? "根组 " + g.name() + " 重复了" : "组 " + g.parent() + " 下的子组 " + g.name() + " 重复了");
            }
            if (g.parent() == null) {
                roots.add(g.name());
            }
            else {
                children.computeIfAbsent(g.parent(), _ -> new ArrayList<>()).add(g);
            }
            groupProblems(path, g, out);
        }
        if (roots.isEmpty()) {
            out.add("没有根组：Trino 会拒绝这个 Trino Engine 的所有查询");
        }
        for (Group g : tree.groups()) {
            if (g.parent() != null && !roots.contains(g.parent())) {
                out.add("组 " + g.name() + " 的上级 " + g.parent() + " 不存在");
            }
        }
        for (Group parent : tree.groups()) {
            if (parent.parent() != null || parent.schedulingPolicy() == null) {
                continue;
            }
            List<Group> subs = children.getOrDefault(parent.name(), List.of());
            long weighted = subs.stream().filter(s -> s.schedulingWeight() != null).count();
            String policy = parent.schedulingPolicy().toUpperCase(Locale.ENGLISH);
            if ((policy.equals("WEIGHTED") || policy.equals("WEIGHTED_FAIR")) && weighted != 0 && weighted != subs.size()) {
                out.add("组 " + parent.name() + " 按权重分配，它的子组要么都设权重，要么都不设");
            }
            if ((policy.equals("FAIR") || policy.equals("QUERY_PRIORITY")) && weighted > 0) {
                out.add("组 " + parent.name() + " 的子组设了权重，它自己必须按权重分配（weighted 或 weighted_fair）");
            }
        }
        if (tree.selectors().isEmpty()) {
            out.add("没有选择器：Trino 会拒绝这个 Trino Engine 的所有查询");
        }
        Set<String> names = new HashSet<>();
        tree.groups().forEach(g -> names.add(g.name()));
        for (Selector s : tree.selectors()) {
            if (!names.contains(s.group())) {
                out.add("选择器指向的组 " + s.group() + " 不存在");
            }
            if (s.clientTags() != null) {
                JsonNode tags = Json.tryParse(s.clientTags());
                boolean ok = tags != null && tags.isArray();
                if (ok) {
                    for (JsonNode t : tags) {
                        ok &= t.isTextual();
                    }
                }
                if (!ok) {
                    out.add("组 " + s.group() + " 的选择器标签要写成 JSON 字符串列表");
                }
            }
        }
        return out;
    }

    private static void groupProblems(String path, Group g, List<String> out)
    {
        String name = g.name();
        if (name == null || name.isEmpty()) {
            out.add("有个组没有名字");
        }
        else if (name.contains(".")) {
            out.add("组名 " + name + " 不能带点");
        }
        else {
            Matcher m = VARIABLE.matcher(name);
            String rest = m.replaceAll("");
            if (rest.contains("$") || rest.contains("{") || rest.contains("}")) {
                out.add("组名 " + name + " 里有多余的 $、{ 或 }");
            }
        }
        if (g.softMemoryLimit() != null && !validMemory(g.softMemoryLimit())) {
            out.add("组 " + path + " 的内存 " + g.softMemoryLimit() + " 写法不对，要写成 560MB 这样的大小或不超过 100% 的比例");
        }
        if (g.maxQueued() < 0) {
            out.add("组 " + path + " 的排队上限不能小于 0");
        }
        if (g.hardConcurrencyLimit() < 0) {
            out.add("组 " + path + " 的并发上限不能小于 0");
        }
        if (g.schedulingPolicy() != null && !POLICIES.contains(g.schedulingPolicy().toUpperCase(Locale.ENGLISH))) {
            out.add("组 " + path + " 的分配方式 " + g.schedulingPolicy() + " 不对，只能是 fair、weighted、weighted_fair、query_priority");
        }
        if (g.schedulingWeight() != null && g.schedulingWeight() <= 0) {
            out.add("组 " + path + " 的权重要大于 0");
        }
    }

    /** A percentage up to 100%, or a size Trino reads with airlift's DataSize, such as {@code 560MB} (units are case-sensitive). */
    static boolean validMemory(String value)
    {
        Matcher pct = PERCENT.matcher(value);
        if (pct.matches()) {
            try {
                return Double.parseDouble(pct.group(1)) / 100 <= 1.0;
            }
            catch (NumberFormatException e) {
                return false;
            }
        }
        return dataSize(value).isPresent();
    }

    private static Optional<DataSize> dataSize(String value)
    {
        if (value == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(DataSize.valueOf(value));
        }
        catch (IllegalArgumentException e) {
            // not a size, or too large for a long number of bytes
            return Optional.empty();
        }
    }

    // ---------------------------------------------------------------- API output

    public static Map<String, Object> partsJson(Map<Part, Numbers> parts)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        for (Part p : Part.values()) {
            Numbers n = parts.get(p);
            if (n == null) {
                continue;
            }
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("maxConcurrency", n.maxConcurrency());
            one.put("maxQueued", n.maxQueued());
            one.put("memoryMb", n.memoryMb());
            if (!p.isRoot()) {
                one.put("weight", n.weight());
            }
            m.put(p.id(), one);
        }
        return m;
    }

    /** The fixed parts in display order, for the UI. */
    public static List<Map<String, Object>> partList()
    {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Part p : Part.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("part", p.id());
            m.put("label", p.label());
            m.put("workloads", p.workloads());
            m.put("root", p.isRoot());
            out.add(m);
        }
        return out;
    }
}
