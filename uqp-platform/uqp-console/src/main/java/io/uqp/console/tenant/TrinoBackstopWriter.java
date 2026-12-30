package io.uqp.console.tenant;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.db.Rows;
import io.uqp.console.db.Sql;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import io.uqp.console.tenant.TrinoBackstop.Cluster;
import io.uqp.console.tenant.TrinoBackstop.ExistingGroup;
import io.uqp.console.tenant.TrinoBackstop.Group;
import io.uqp.console.tenant.TrinoBackstop.Numbers;
import io.uqp.console.tenant.TrinoBackstop.Part;
import io.uqp.console.tenant.TrinoBackstop.Selector;
import io.uqp.console.tenant.TrinoBackstop.Tree;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.statement.Update;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Writes a cluster's backstop numbers (uqp_trino_backstop) as its fixed tree into Trino's resource-group database,
 * which Trino re-reads every second. Trino creates the tables; the console only writes rows of its own environments:
 * holding a PostgreSQL advisory lock, in one transaction, it updates each group and selector in place, inserts what is
 * missing and deletes what does not belong to the tree, with {@code environment}, {@code scheduling_policy} and
 * {@code scheduling_weight} always written. The whole tree is checked against Trino's rules first: one bad row makes
 * Trino keep its old configuration and, an hour later, fail every new query. The console writes every stored tree at
 * start and each tree again after it is edited.
 */
public final class TrinoBackstopWriter
{
    private static final Logger log = LoggerFactory.getLogger(TrinoBackstopWriter.class);
    public static final String LOCK_NAME = "uqp-trino-backstop";
    private static final Pattern SCHEMA = Pattern.compile("^[A-Za-z0-9_]{1,64}$");
    /** Selector columns that are not conditions. */
    private static final Set<String> SELECTOR_NON_MATCHERS = Set.of("id", "resource_group_id", "priority", "client_tags");

    /** Whether Trino's tables hold the tree the stored numbers describe. */
    public enum Sync
    {
        IN_SYNC,
        OUT_OF_SYNC,
        /** No group of this environment yet: Trino refuses every query of the cluster. */
        NOT_WRITTEN,
        /** Trino's tables cannot be read (not created yet, or no access). */
        UNKNOWN
    }

    /** What one write changed. */
    public record Outcome(String cluster, String environment, int inserted, int updated, int deleted)
    {
        public boolean changed()
        {
            return inserted + updated + deleted > 0;
        }
    }

    /** A row of Trino's resource_groups as read. */
    record CurrentGroup(long id, String name, Long parent, String softMemoryLimit, int maxQueued, Integer softConcurrencyLimit,
            int hardConcurrencyLimit, String schedulingPolicy, Integer schedulingWeight, Boolean jmxExport, String softCpuLimit,
            String hardCpuLimit, String hardPhysicalDataScanLimit) {}

    /** A row of Trino's selectors as read; matchers are every condition column that is set. */
    record CurrentSelector(long id, long groupId, long priority, String clientTags, Map<String, String> matchers) {}

    record GroupWrite(long id, Group group) {}

    record SelectorWrite(long id, Selector selector) {}

    /** The changes that turn the current rows into the tree. Deletes are listed children first. */
    record Plan(Map<String, Long> kept, List<GroupWrite> groupUpdates, List<Group> groupInserts, List<Long> groupDeletes,
            List<SelectorWrite> selectorUpdates, List<Selector> selectorInserts, List<Long> selectorDeletes)
    {
        boolean isEmpty()
        {
            return groupUpdates.isEmpty() && groupInserts.isEmpty() && groupDeletes.isEmpty()
                    && selectorUpdates.isEmpty() && selectorInserts.isEmpty() && selectorDeletes.isEmpty();
        }
    }

    private final Jdbi config;
    private final Jdbi rg;
    private final String schema;
    private final int lockWaitSeconds;
    private final TrinoInfoClient info;

    /**
     * @param config the console's database (uqp_trino_backstop)
     * @param rg a connection that can write Trino's resource-group tables (may be the same as config)
     * @param schema the database holding Trino's tables (for example {@code trino_rg}); null for rg's own database
     */
    public TrinoBackstopWriter(Jdbi config, Jdbi rg, String schema, int lockWaitSeconds, TrinoInfoClient info)
    {
        if (schema != null && !SCHEMA.matcher(schema).matches()) {
            throw new IllegalArgumentException("Invalid schema name for Trino's resource groups: " + schema);
        }
        this.config = config;
        this.rg = rg;
        this.schema = schema;
        this.lockWaitSeconds = lockWaitSeconds;
        this.info = info;
    }

    // ---------------------------------------------------------------- stored numbers

    /** The stored numbers of one cluster; empty when it has none. */
    public static Optional<Cluster> stored(Handle h, String cluster)
    {
        return stored(h, cluster, false);
    }

    private static Optional<Cluster> stored(Handle h, String cluster, boolean lockRows)
    {
        List<Map<String, Object>> rows = h.createQuery("SELECT * FROM uqp_trino_backstop WHERE cluster = :c ORDER BY part" + (lockRows ? " FOR SHARE" : ""))
                .bind("c", cluster).mapToMap().list();
        return rows.isEmpty() ? Optional.empty() : Optional.of(cluster(cluster, rows));
    }

    /** All clusters with stored numbers, by name. */
    public static List<Cluster> storedAll(Handle h)
    {
        Map<String, List<Map<String, Object>>> byCluster = new LinkedHashMap<>();
        h.createQuery("SELECT * FROM uqp_trino_backstop ORDER BY cluster, part").mapToMap()
                .forEach(row -> byCluster.computeIfAbsent(String.valueOf(row.get("cluster")), _ -> new ArrayList<>()).add(row));
        List<Cluster> out = new ArrayList<>();
        byCluster.forEach((name, rows) -> out.add(cluster(name, rows)));
        return out;
    }

    private static Cluster cluster(String name, List<Map<String, Object>> rows)
    {
        Map<Part, Numbers> parts = new EnumMap<>(Part.class);
        String environment = Rows.text(rows.getFirst().get("environment"));
        for (Map<String, Object> row : rows) {
            if (!Objects.equals(environment, Rows.text(row.get("environment")))) {
                environment = null;
            }
            Part part = Part.of(String.valueOf(row.get("part")));
            if (part == null) {
                continue;
            }
            parts.put(part, new Numbers(Rows.intOr(row.get("max_concurrency"), 0), Rows.intOr(row.get("max_queued"), 0),
                    Rows.intOr(row.get("memory_mb"), 0), part.isRoot() ? null : Rows.intOrNull(row.get("weight"))));
        }
        return new Cluster(name, environment, parts);
    }

    // ---------------------------------------------------------------- write

    /** The coordinator identity obtained before taking the resource-group database lock. */
    public record Target(String cluster, String url, String environment)
    {
        public void requireEnvironment(String storedEnvironment)
        {
            if (!environment.equals(storedEnvironment)) {
                throw new ApiException(409, "ENVIRONMENT_CHANGED", "Trino Engine " + cluster + " 报告的 environment 为 " + environment
                        + "，请按实际环境重新保存兜底配置", "environment", Map.of());
            }
        }
    }

    public Target probe(String cluster, String url)
    {
        try {
            return new Target(cluster, url, TrinoBackstop.parseEnvironment(info.environment(url)));
        }
        catch (IOException | IllegalArgumentException | ApiException e) {
            throw new ApiException(502, "TRINO_UNREACHABLE", "读不到 Trino Engine " + cluster + " 的 environment：" + e.getMessage());
        }
    }

    public Target registeredTarget(Handle h, String cluster)
    {
        String url = requireRegisteredUrl(h, cluster);
        return probe(cluster, url);
    }

    /** Reads the registered backend URL on a short handle, releases it, then probes {@code GET /v1/info}. */
    public Target registeredTarget(String cluster)
    {
        String url = config.withHandle(h -> requireRegisteredUrl(h, cluster));
        return probe(cluster, url);
    }

    public String requireRegisteredUrl(Handle h, String cluster)
    {
        return registeredUrl(h, cluster, false)
                .orElseThrow(() -> ApiException.notFound("没有名为 " + cluster + " 的 Trino Engine，请先登记"));
    }

    private static Optional<String> registeredUrl(Handle h, String cluster, boolean lockRow)
    {
        if (!Sql.tableExists(h, "gateway_backend")) {
            return Optional.empty();
        }
        return h.createQuery("SELECT backend_url FROM gateway_backend WHERE name = :cluster" + (lockRow ? " FOR SHARE" : ""))
                .bind("cluster", cluster).mapTo(String.class).findOne();
    }

    public static void checkBinding(Handle h, Target target, boolean registering)
    {
        // Only registration has no backend row yet. Serialize same-cluster registration with a short PostgreSQL
        // transaction-scoped advisory lock (never a table lock on gateway_backend); skipped on H2/non-PostgreSQL.
        if (registering && Sql.tableExists(h, "gateway_backend") && isPostgres(h)) {
            Boolean locked = h.createQuery("SELECT pg_try_advisory_xact_lock(hashtext(:key))")
                    .bind("key", "uqp-gateway-backend:" + target.cluster())
                    .mapTo(Boolean.class)
                    .one();
            if (!Boolean.TRUE.equals(locked)) {
                throw ApiException.conflict("BACKSTOP_BUSY", "Trino Engine " + target.cluster() + " 正在登记中，请稍后重试");
            }
        }
        Optional<String> url = registeredUrl(h, target.cluster(), true);
        if (url.isEmpty() ? !registering : !target.url().equals(url.get())) {
            throw ApiException.conflict("ENVIRONMENT_CHANGED", "Trino Engine " + target.cluster() + " 的登记地址已变更，请重新读取后重试");
        }
    }

    private static boolean isPostgres(Handle h)
    {
        try {
            String product = h.getConnection().getMetaData().getDatabaseProductName();
            return product != null && product.toLowerCase(Locale.ROOT).contains("postgresql");
        }
        catch (SQLException e) {
            return false;
        }
    }

    /**
     * Writes the stored numbers of one cluster as its tree. The numbers are read after the lock is taken, so of two
     * saves racing, the tree ends up with the numbers saved last. Never holds an open {@code uqp_gateway} transaction
     * while executing remote {@code trino_rg} writes or outbound HTTP {@code /v1/info} probes.
     */
    public Outcome apply(String cluster)
    {
        Target target = registeredTarget(cluster);
        return apply(target, false);
    }

    public Outcome applyBeforeRegistration(String cluster, String candidateUrl)
    {
        return apply(probe(cluster, candidateUrl), true);
    }

    private Outcome apply(Target target, boolean registering)
    {
        String cluster = target.cluster();
        return rg.withHandle(h -> {
            lock(h);
            try {
                Tree tree = config.inTransaction(ch -> {
                    checkBinding(ch, target, registering);
                    Cluster c = stored(ch, cluster, true).orElseThrow(() -> ApiException.notFound("Trino Engine " + cluster + " 还没有兜底数值"));
                    if (c.parts().size() != Part.values().length || c.environment() == null) {
                        throw ApiException.conflict("BACKSTOP_INCOMPLETE", "Trino Engine " + cluster + " 的兜底配置不全或各层环境不一致，请重新保存");
                    }
                    target.requireEnvironment(c.environment());
                    Tree built = TrinoBackstop.tree(c);
                    List<String> problems = TrinoBackstop.problems(built);
                    if (!problems.isEmpty()) {
                        throw new ApiException(400, "BACKSTOP_INVALID", "这些数值写进 Trino 后 Trino 会读不了，没有写入：" + String.join("；", problems),
                                null, Map.of("problems", problems));
                    }
                    return built;
                });
                // uqp_gateway transaction is closed before writing to Trino's resource-group database.
                Outcome outcome = h.inTransaction(tx -> write(tx, cluster, tree));
                log.info("Trino backstop of {} written to environment {}: {} inserted, {} updated, {} deleted",
                        cluster, tree.environment(), outcome.inserted(), outcome.updated(), outcome.deleted());
                return outcome;
            }
            finally {
                unlock(h);
            }
        });
    }

    /**
     * Writes every stored tree, as at console start; a cluster that fails is logged and the others are still written.
     *
     * @return the clusters whose tree could not be written, with the reason
     */
    public Map<String, String> reconcileAll()
    {
        Map<String, String> failed = new LinkedHashMap<>();
        List<Cluster> clusters;
        try {
            clusters = config.withHandle(TrinoBackstopWriter::storedAll);
        }
        catch (RuntimeException e) {
            log.warn("Could not read the stored Trino backstop numbers: {}", e.toString());
            return Map.of("*", e.toString());
        }
        for (Cluster c : clusters) {
            try {
                Outcome o = apply(c.cluster());
                if (o.changed()) {
                    log.warn("Trino backstop of {} differed from the stored numbers and was rewritten", c.cluster());
                }
            }
            catch (RuntimeException e) {
                failed.put(c.cluster(), e.getMessage());
                log.warn("Could not write the Trino backstop of {} at start: {}", c.cluster(), e.getMessage());
            }
        }
        return failed;
    }

    /** Whether Trino's tables hold exactly the tree of these numbers (read only). */
    public Sync check(Cluster c)
    {
        if (c.environment() == null || c.parts().size() != Part.values().length) {
            return Sync.OUT_OF_SYNC;
        }
        try {
            Target target = registeredTarget(c.cluster());
            if (!target.environment().equals(c.environment())) {
                return Sync.OUT_OF_SYNC;
            }
            boolean matches = config.inTransaction(ch -> {
                checkBinding(ch, target, false);
                return stored(ch, c.cluster(), true).filter(c::equals).isPresent();
            });
            if (!matches) {
                return Sync.UNKNOWN;
            }
            return rg.withHandle(h -> {
                if (!tablesExist(h)) {
                    return Sync.UNKNOWN;
                }
                List<CurrentGroup> groups = loadGroups(h, c.environment(), false);
                if (groups.isEmpty()) {
                    return Sync.NOT_WRITTEN;
                }
                Plan plan = plan(groups, loadSelectors(h, c.environment(), false), TrinoBackstop.tree(c));
                return plan.isEmpty() ? Sync.IN_SYNC : Sync.OUT_OF_SYNC;
            });
        }
        catch (RuntimeException e) {
            log.warn("Could not read Trino's resource groups of {}: {}", c.environment(), e.toString());
            return Sync.UNKNOWN;
        }
    }

    /**
     * The numbers of the tree already in Trino's database for an environment (for example the one the deployment
     * seeds), when it has the fixed shape; empty when there is none, it has another shape, or it cannot be read.
     */
    public Optional<Map<Part, Numbers>> existing(String environment)
    {
        try {
            return rg.withHandle(h -> {
                if (!tablesExist(h)) {
                    return Optional.<Map<Part, Numbers>>empty();
                }
                List<ExistingGroup> groups = loadGroups(h, environment, false).stream()
                        .map(g -> new ExistingGroup(g.id(), g.name(), g.parent(), g.softMemoryLimit(), g.maxQueued(), g.hardConcurrencyLimit(), g.schedulingWeight()))
                        .toList();
                return TrinoBackstop.numbersOf(groups);
            });
        }
        catch (RuntimeException e) {
            log.warn("Could not read Trino's resource groups of {}: {}", environment, e.toString());
            return Optional.empty();
        }
    }

    private Outcome write(Handle tx, String cluster, Tree tree)
    {
        if (!tablesExist(tx)) {
            throw new ApiException(503, "TRINO_RG_NOT_READY", "Trino 资源组库里还没有表。表由 Trino 第一次启动时自己建，请等 Trino 起来后再写入");
        }
        if (!columns(tx, "selectors").contains("id")) {
            throw new ApiException(503, "TRINO_RG_TOO_OLD", "Trino 资源组库的表是旧版本（selectors 没有 id 列），请先升级 Trino");
        }
        int shared = tx.createQuery("SELECT COUNT(*) FROM " + table("resource_groups") + " WHERE environment IS NULL").mapTo(Integer.class).one();
        if (shared > 0) {
            throw ApiException.conflict("TRINO_RG_SHARED_ROWS",
                    "Trino 资源组库里有 " + shared + " 个不分 Trino Engine 的组（environment 为空），它们会混进每个 Trino Engine 的配置。请先删掉这些行，再写入");
        }
        String env = tree.environment();
        List<CurrentGroup> groups = loadGroups(tx, env, true);
        List<CurrentSelector> selectors = loadSelectors(tx, env, true);
        Plan plan = plan(groups, selectors, tree);
        execute(tx, plan, env);
        return new Outcome(cluster, env,
                plan.groupInserts().size() + plan.selectorInserts().size(),
                plan.groupUpdates().size() + plan.selectorUpdates().size(),
                plan.groupDeletes().size() + plan.selectorDeletes().size());
    }

    /**
     * The changes that make one environment's rows exactly the tree: the oldest row with the right (parent, name) is
     * kept and updated in place; duplicates and rows outside the tree are deleted; missing groups are inserted. Each
     * wanted selector takes, within its group, the oldest selector with the same client tags, else the oldest one not
     * taken yet, and updates it in place; the environment's other selectors are deleted.
     */
    static Plan plan(List<CurrentGroup> groups, List<CurrentSelector> selectors, Tree tree)
    {
        Map<String, Long> kept = new LinkedHashMap<>();
        Group root = tree.groups().stream().filter(g -> g.parent() == null).findFirst().orElseThrow();
        Long rootId = groups.stream()
                .filter(g -> g.parent() == null && root.name().equals(g.name()))
                .map(CurrentGroup::id)
                .min(Comparator.naturalOrder())
                .orElse(null);
        if (rootId != null) {
            kept.put(root.name(), rootId);
        }
        for (Group child : tree.groups()) {
            if (child.parent() == null || rootId == null) {
                continue;
            }
            groups.stream()
                    .filter(g -> rootId.equals(g.parent()) && child.name().equals(g.name()))
                    .map(CurrentGroup::id)
                    .min(Comparator.naturalOrder())
                    .ifPresent(id -> kept.put(child.name(), id));
        }

        Map<Long, CurrentGroup> byId = new HashMap<>();
        groups.forEach(g -> byId.put(g.id(), g));
        List<GroupWrite> updates = new ArrayList<>();
        List<Group> inserts = new ArrayList<>();
        for (Group want : tree.groups()) {
            Long id = kept.get(want.name());
            if (id == null) {
                inserts.add(want);
            }
            else if (!same(byId.get(id), want, want.parent() == null ? null : rootId)) {
                updates.add(new GroupWrite(id, want));
            }
        }
        Set<Long> keptIds = new HashSet<>(kept.values());
        List<Long> deletes = groups.stream()
                .filter(g -> !keptIds.contains(g.id()))
                .sorted(Comparator.comparingInt((CurrentGroup g) -> depth(g, byId)).reversed().thenComparing(CurrentGroup::id))
                .map(CurrentGroup::id)
                .toList();

        Map<Long, List<CurrentSelector>> byGroup = new HashMap<>();
        selectors.stream()
                .sorted(Comparator.comparingLong(CurrentSelector::id))
                .forEach(s -> byGroup.computeIfAbsent(s.groupId(), _ -> new ArrayList<>()).add(s));
        Set<Long> taken = new HashSet<>();
        Map<Selector, CurrentSelector> matched = new LinkedHashMap<>();
        // First the selectors whose tags already match, so an unchanged selector is never rewritten.
        for (Selector want : tree.selectors()) {
            Long groupId = kept.get(want.group());
            if (groupId == null) {
                continue;
            }
            byGroup.getOrDefault(groupId, List.of()).stream()
                    .filter(s -> !taken.contains(s.id()) && sameTags(s.clientTags(), want.clientTags()))
                    .findFirst()
                    .ifPresent(s -> {
                        taken.add(s.id());
                        matched.put(want, s);
                    });
        }
        List<SelectorWrite> selectorUpdates = new ArrayList<>();
        List<Selector> selectorInserts = new ArrayList<>();
        for (Selector want : tree.selectors()) {
            CurrentSelector have = matched.get(want);
            if (have == null) {
                Long groupId = kept.get(want.group());
                have = groupId == null ? null : byGroup.getOrDefault(groupId, List.of()).stream()
                        .filter(s -> !taken.contains(s.id()))
                        .findFirst()
                        .orElse(null);
                if (have != null) {
                    taken.add(have.id());
                }
            }
            if (have == null) {
                selectorInserts.add(want);
            }
            else if (!same(have, want)) {
                selectorUpdates.add(new SelectorWrite(have.id(), want));
            }
        }
        List<Long> selectorDeletes = selectors.stream()
                .map(CurrentSelector::id)
                .filter(id -> !taken.contains(id))
                .sorted()
                .toList();
        return new Plan(kept, updates, inserts, deletes, selectorUpdates, selectorInserts, selectorDeletes);
    }

    private static int depth(CurrentGroup g, Map<Long, CurrentGroup> byId)
    {
        int depth = 0;
        Set<Long> seen = new HashSet<>();
        CurrentGroup cur = g;
        while (cur != null && cur.parent() != null && seen.add(cur.id())) {
            depth++;
            cur = byId.get(cur.parent());
        }
        return depth;
    }

    private static boolean same(CurrentGroup have, Group want, Long parentId)
    {
        return have != null
                && Objects.equals(have.name(), want.name())
                && Objects.equals(have.parent(), parentId)
                && Objects.equals(have.softMemoryLimit(), want.softMemoryLimit())
                && have.maxQueued() == want.maxQueued()
                && have.softConcurrencyLimit() == null
                && have.hardConcurrencyLimit() == want.hardConcurrencyLimit()
                && Objects.equals(have.schedulingPolicy(), want.schedulingPolicy())
                && Objects.equals(have.schedulingWeight(), want.schedulingWeight())
                && have.jmxExport() == null
                && have.softCpuLimit() == null
                && have.hardCpuLimit() == null
                && have.hardPhysicalDataScanLimit() == null;
    }

    private static boolean same(CurrentSelector have, Selector want)
    {
        return have.priority() == want.priority() && have.matchers().isEmpty() && sameTags(have.clientTags(), want.clientTags());
    }

    /** Client tags compared as JSON lists, so spacing written by hand does not count as a change. */
    static boolean sameTags(String have, String want)
    {
        if (have == null || want == null) {
            return have == null && want == null;
        }
        JsonNode a = Json.tryParse(have);
        JsonNode b = Json.tryParse(want);
        return a != null && a.equals(b);
    }

    private void execute(Handle tx, Plan plan, String env)
    {
        String groupsTable = table("resource_groups");
        String selectorsTable = table("selectors");
        boolean scanLimit = columns(tx, "resource_groups").contains("hard_physical_data_scan_limit");
        List<String> matcherColumns = columns(tx, "selectors").stream().filter(c -> !SELECTOR_NON_MATCHERS.contains(c)).sorted().toList();

        for (long id : plan.selectorDeletes()) {
            tx.createUpdate("DELETE FROM " + selectorsTable + " WHERE id = :id").bind("id", id).execute();
        }
        for (long id : plan.groupDeletes()) {
            tx.createUpdate("DELETE FROM " + groupsTable + " WHERE resource_group_id = :id").bind("id", id).execute();
        }
        Map<String, Long> ids = new HashMap<>(plan.kept());
        String setColumns = "name = :name, soft_memory_limit = :mem, max_queued = :queued, soft_concurrency_limit = NULL, "
                + "hard_concurrency_limit = :hard, scheduling_policy = :policy, scheduling_weight = :weight, jmx_export = NULL, "
                + "soft_cpu_limit = NULL, hard_cpu_limit = NULL" + (scanLimit ? ", hard_physical_data_scan_limit = NULL" : "")
                + ", parent = :parent, environment = :env";
        // The root first, so its parts can point at it.
        List<GroupWrite> updates = plan.groupUpdates().stream().sorted(Comparator.comparing(w -> w.group().parent() != null)).toList();
        for (GroupWrite w : updates) {
            bindGroup(tx.createUpdate("UPDATE " + groupsTable + " SET " + setColumns + " WHERE resource_group_id = :id"), w.group(), ids, env)
                    .bind("id", w.id())
                    .execute();
        }
        List<Group> inserts = plan.groupInserts().stream().sorted(Comparator.comparing(g -> g.parent() != null)).toList();
        for (Group g : inserts) {
            long id = bindGroup(tx.createUpdate("INSERT INTO " + groupsTable
                            + " (name, soft_memory_limit, max_queued, soft_concurrency_limit, hard_concurrency_limit, scheduling_policy, scheduling_weight, parent, environment)"
                            + " VALUES (:name, :mem, :queued, NULL, :hard, :policy, :weight, :parent, :env)"), g, ids, env)
                    .executeAndReturnGeneratedKeys("resource_group_id")
                    .mapTo(Long.class)
                    .one();
            ids.put(g.name(), id);
        }
        String clearMatchers = matcherColumns.stream().map(c -> c + " = NULL").collect(Collectors.joining(", "));
        for (SelectorWrite w : plan.selectorUpdates()) {
            bindTags(tx.createUpdate("UPDATE " + selectorsTable + " SET resource_group_id = :group, priority = :priority, client_tags = :tags"
                            + (clearMatchers.isEmpty() ? "" : ", " + clearMatchers) + " WHERE id = :id"), w.selector().clientTags())
                    .bind("group", ids.get(w.selector().group()))
                    .bind("priority", w.selector().priority())
                    .bind("id", w.id())
                    .execute();
        }
        for (Selector s : plan.selectorInserts()) {
            bindTags(tx.createUpdate("INSERT INTO " + selectorsTable + " (resource_group_id, priority, client_tags) VALUES (:group, :priority, :tags)"),
                    s.clientTags())
                    .bind("group", ids.get(s.group()))
                    .bind("priority", s.priority())
                    .execute();
        }
    }

    private static Update bindGroup(Update update, Group g, Map<String, Long> ids, String env)
    {
        update.bind("name", g.name())
                .bind("mem", g.softMemoryLimit())
                .bind("queued", g.maxQueued())
                .bind("hard", g.hardConcurrencyLimit())
                .bind("policy", g.schedulingPolicy())
                .bind("env", env);
        if (g.schedulingWeight() == null) {
            update.bindNull("weight", Types.INTEGER);
        }
        else {
            update.bind("weight", g.schedulingWeight());
        }
        Long parent = g.parent() == null ? null : ids.get(g.parent());
        if (parent == null) {
            update.bindNull("parent", Types.BIGINT);
        }
        else {
            update.bind("parent", parent);
        }
        return update;
    }

    private static Update bindTags(Update update, String tags)
    {
        return tags == null ? update.bindNull("tags", Types.VARCHAR) : update.bind("tags", tags);
    }

    // ---------------------------------------------------------------- reads

    private List<CurrentGroup> loadGroups(Handle h, String env, boolean forUpdate)
    {
        boolean scanLimit = columns(h, "resource_groups").contains("hard_physical_data_scan_limit");
        return h.createQuery("SELECT resource_group_id, name, parent, soft_memory_limit, max_queued, soft_concurrency_limit, hard_concurrency_limit,"
                        + " scheduling_policy, scheduling_weight, jmx_export, soft_cpu_limit, hard_cpu_limit"
                        + (scanLimit ? ", hard_physical_data_scan_limit" : "")
                        + " FROM " + table("resource_groups") + " WHERE environment = :env ORDER BY resource_group_id" + (forUpdate ? " FOR UPDATE" : ""))
                .bind("env", env)
                .mapToMap()
                .map(row -> new CurrentGroup(
                        Rows.longOrNull(row.get("resource_group_id")),
                        (String) row.get("name"),
                        Rows.longOrNull(row.get("parent")),
                        (String) row.get("soft_memory_limit"),
                        Rows.intOr(row.get("max_queued"), 0),
                        Rows.intOrNull(row.get("soft_concurrency_limit")),
                        Rows.intOr(row.get("hard_concurrency_limit"), 0),
                        (String) row.get("scheduling_policy"),
                        Rows.intOrNull(row.get("scheduling_weight")),
                        row.get("jmx_export") == null ? null : Rows.bool(row.get("jmx_export")),
                        (String) row.get("soft_cpu_limit"),
                        (String) row.get("hard_cpu_limit"),
                        (String) row.get("hard_physical_data_scan_limit")))
                .list();
    }

    private List<CurrentSelector> loadSelectors(Handle h, String env, boolean forUpdate)
    {
        List<String> matcherColumns = columns(h, "selectors").stream().filter(c -> !SELECTOR_NON_MATCHERS.contains(c)).sorted().toList();
        String extra = matcherColumns.stream().map(c -> "s." + c).collect(Collectors.joining(", "));
        return h.createQuery("SELECT s.id, s.resource_group_id, s.priority, s.client_tags" + (extra.isEmpty() ? "" : ", " + extra)
                        + " FROM " + table("selectors") + " s JOIN " + table("resource_groups") + " r ON s.resource_group_id = r.resource_group_id"
                        + " WHERE r.environment = :env ORDER BY s.id" + (forUpdate ? " FOR UPDATE" : ""))
                .bind("env", env)
                .mapToMap()
                .map(row -> {
                    Map<String, String> matchers = new LinkedHashMap<>();
                    for (String c : matcherColumns) {
                        if (row.get(c) != null) {
                            matchers.put(c, String.valueOf(row.get(c)));
                        }
                    }
                    return new CurrentSelector(Rows.longOrNull(row.get("id")), Rows.longOrNull(row.get("resource_group_id")),
                            Rows.longOrNull(row.get("priority")), (String) row.get("client_tags"), matchers);
                })
                .list();
    }

    private boolean tablesExist(Handle h)
    {
        return !columns(h, "resource_groups").isEmpty() && !columns(h, "selectors").isEmpty();
    }

    /** Column names of one of Trino's tables, lower case; empty when the table does not exist. */
    private Set<String> columns(Handle h, String table)
    {
        String where = schema == null ? "table_schema = current_schema()" : "table_schema = :schema";
        var query = h.createQuery("SELECT LOWER(column_name) FROM information_schema.columns WHERE " + where + " AND table_name = :t").bind("t", table);
        if (schema != null) {
            query.bind("schema", schema);
        }
        return new HashSet<>(query.mapTo(String.class).list());
    }

    private String table(String name)
    {
        return schema == null ? "\"" + name + "\"" : "\"" + schema + "\".\"" + name + "\"";
    }

    private void lock(Handle h)
    {
        long deadline = System.nanoTime() + Math.max(0L, lockWaitSeconds) * 1_000_000_000L;
        while (true) {
            Boolean got = h.createQuery("SELECT pg_try_advisory_lock(hashtext(:name))").bind("name", LOCK_NAME).mapTo(Boolean.class).one();
            if (Boolean.TRUE.equals(got)) {
                return;
            }
            if (System.nanoTime() >= deadline) {
                throw ApiException.conflict("BACKSTOP_BUSY", "另一个控制台正在写 Trino 资源组，请过几秒再试");
            }
            try {
                Thread.sleep(100);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw ApiException.conflict("BACKSTOP_BUSY", "另一个控制台正在写 Trino 资源组，请过几秒再试");
            }
        }
    }

    private static void unlock(Handle h)
    {
        boolean unlocked = false;
        try {
            unlocked = h.createQuery("SELECT pg_advisory_unlock(hashtext(:name))").bind("name", LOCK_NAME).mapTo(Boolean.class).findOne().orElse(false);
        }
        catch (RuntimeException e) {
            log.warn("Could not release {}: {}", LOCK_NAME, e.toString());
        }
        if (!unlocked) {
            // Evict the connection from HikariCP so a session-level advisory lock never leaks back into the pool.
            try {
                h.getConnection().abort(Runnable::run);
            }
            catch (Exception abortEx) {
                log.warn("Could not abort locked connection after failed {}: {}", LOCK_NAME, abortEx.toString());
            }
        }
    }
}
