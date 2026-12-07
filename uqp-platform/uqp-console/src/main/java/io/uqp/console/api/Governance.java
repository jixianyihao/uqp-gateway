package io.uqp.console.api;

import io.uqp.console.db.Rows;
import io.uqp.console.policy.QuotaOverride;
import io.uqp.console.policy.ResourceGroup;
import io.uqp.console.policy.Rule;
import io.uqp.console.tenant.Tenants;
import org.jdbi.v3.core.Handle;

import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

/**
 * Loads resource groups, grouping rules and temporary raises the way the gateway loads them
 * (UqpAnalyticConfigStore#loadFromDb), and renders them in the API's shapes.
 */
final class Governance
{
    private Governance() {}

    /** All resource groups by name. */
    static Map<String, ResourceGroup> groups(Handle h)
    {
        Map<String, ResourceGroup> out = new TreeMap<>();
        h.createQuery("SELECT * FROM uqp_resource_group").mapToMap().forEach(row -> {
            ResourceGroup g = group(row);
            out.put(g.name(), g);
        });
        return out;
    }

    /** One resource group from its row (a NULL concurrency cap is 0, no cap, as the gateway reads it). */
    static ResourceGroup group(Map<String, Object> row)
    {
        String tenant = Rows.text(row.get("tenant"));
        return new ResourceGroup(
                Objects.toString(row.get("name"), "").trim(),
                tenant == null ? Tenants.PUBLIC : tenant,
                Rows.intOr(row.get("is_default"), 0) == 1,
                Rows.intOr(row.get("max_concurrency"), 0),
                Rows.intOr(row.get("max_concurrency_per_account"), 0),
                Rows.longOrNull(row.get("cpu_1d_sec")),
                Rows.longOrNull(row.get("cpu_7d_sec")),
                Rows.longOrNull(row.get("account_cpu_1d_sec")),
                Rows.longOrNull(row.get("account_cpu_7d_sec")),
                Rows.longOrNull(row.get("spark_1d_sec")),
                Rows.longOrNull(row.get("spark_7d_sec")),
                Rows.longOrNull(row.get("account_spark_1d_sec")),
                Rows.longOrNull(row.get("account_spark_7d_sec")),
                Rows.intOrNull(row.get("trino_max_run_time_sec")),
                Rows.intOrNull(row.get("trino_max_cpu_time_sec")),
                Rows.longOrNull(row.get("trino_max_scan_bytes")),
                Rows.longOrNull(row.get("trino_max_memory_bytes")),
                Rows.intOrNull(row.get("spark_max_run_time_sec")),
                Rows.text(row.get("trino_group")),
                Rows.text(row.get("spark_pool")),
                Rows.intOrNull(row.get("trino_max_concurrency")),
                Rows.intOrNull(row.get("trino_max_concurrency_per_account")),
                Rows.intOrNull(row.get("spark_max_concurrency")),
                Rows.intOrNull(row.get("spark_max_concurrency_per_account")),
                Rows.intOrNull(row.get("db_max_concurrency")),
                Rows.intOrNull(row.get("db_max_concurrency_per_account")));
    }

    /** Rules in the order they are tried: priority, then id. */
    static List<Rule> rules(Handle h)
    {
        return h.createQuery("SELECT * FROM uqp_rg_rule ORDER BY priority, id").mapToMap().map(Governance::rule).list();
    }

    /** The rules the gateway loads, and the ids of rows it skips because it cannot read them. */
    record GatewayRules(List<Rule> rules, List<Long> skipped) {}

    /** Rules as the gateway loads them (UqpAnalyticConfigStore): an unreadable row is dropped, never widened. */
    static GatewayRules gatewayRules(Handle h)
    {
        List<Rule> rules = new ArrayList<>();
        List<Long> skipped = new ArrayList<>();
        for (Map<String, Object> row : h.createQuery("SELECT * FROM uqp_rg_rule ORDER BY priority, id").mapToMap().list()) {
            Optional<Rule> rule = gatewayRule(row);
            if (rule.isPresent()) {
                rules.add(rule.get());
            }
            else {
                Long id = Rows.longOrNull(row.get("id"));
                skipped.add(id == null ? 0 : id);
            }
        }
        return new GatewayRules(List.copyOf(rules), List.copyOf(skipped));
    }

    /**
     * One rule the way the gateway reads it, or empty when the gateway skips the row: no resource group, a list column
     * that is not a JSON array (or holds only blank values), or a time window that is not {@code HH:mm-HH:mm}.
     */
    static Optional<Rule> gatewayRule(Map<String, Object> row)
    {
        String group = Rows.text(row.get("resource_group"));
        Optional<List<String>> accounts = Rows.strictStringList(row.get("accounts"), UnaryOperator.identity());
        Optional<List<String>> roles = Rows.strictStringList(row.get("data_roles"), UnaryOperator.identity());
        Optional<List<String>> depts = Rows.strictStringList(row.get("depts"), UnaryOperator.identity());
        Optional<List<String>> workloads = Rows.strictStringList(row.get("workloads"), w -> w.toUpperCase(Locale.ENGLISH));
        Optional<List<String>> sources = Rows.strictStringList(row.get("data_sources"), UnaryOperator.identity());
        Optional<List<String>> windows = Rows.strictStringList(row.get("time_windows"), UnaryOperator.identity());
        if (group == null || accounts.isEmpty() || roles.isEmpty() || depts.isEmpty() || workloads.isEmpty()
                || sources.isEmpty() || windows.isEmpty() || !windows.get().stream().allMatch(Governance::readableWindow)) {
            return Optional.empty();
        }
        Long id = Rows.longOrNull(row.get("id"));
        return Optional.of(new Rule(id == null ? 0 : id, Rows.intOr(row.get("priority"), 100), group,
                accounts.get(), roles.get(), depts.get(), workloads.get(), sources.get(), windows.get()));
    }

    private static boolean readableWindow(String window)
    {
        String[] parts = window.split("-", 2);
        if (parts.length != 2) {
            return false;
        }
        try {
            LocalTime.parse(parts[0].trim());
            LocalTime.parse(parts[1].trim());
            return true;
        }
        catch (DateTimeParseException e) {
            return false;
        }
    }

    static Rule rule(Map<String, Object> row)
    {
        Long id = Rows.longOrNull(row.get("id"));
        return new Rule(
                id == null ? 0 : id,
                Rows.intOr(row.get("priority"), 100),
                Objects.toString(row.get("resource_group"), "").trim(),
                Rows.stringList(row.get("accounts")),
                Rows.stringList(row.get("data_roles")),
                Rows.stringList(row.get("depts")),
                Rows.stringList(row.get("workloads")),
                Rows.stringList(row.get("data_sources")),
                Rows.stringList(row.get("time_windows")));
    }

    /** Raises that have not expired yet, in id order. */
    static List<QuotaOverride> activeOverrides(Handle h)
    {
        return h.createQuery("SELECT * FROM uqp_quota_override WHERE resource_group IS NOT NULL AND expires_at > (CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC') ORDER BY id")
                .mapToMap()
                .map(Governance::override)
                .list()
                .stream()
                .filter(o -> o.expiresAt() != null)
                .toList();
    }

    static QuotaOverride override(Map<String, Object> row)
    {
        Long id = Rows.longOrNull(row.get("id"));
        return new QuotaOverride(
                id == null ? 0 : id,
                Objects.toString(row.get("resource_group"), "").trim(),
                Rows.text(row.get("account")),
                Rows.intOrNull(row.get("max_concurrency")),
                Rows.intOrNull(row.get("max_concurrency_per_account")),
                Rows.longOrNull(row.get("cpu_1d_sec")),
                Rows.longOrNull(row.get("cpu_7d_sec")),
                Rows.longOrNull(row.get("spark_1d_sec")),
                Rows.longOrNull(row.get("spark_7d_sec")),
                Rows.instant(row.get("expires_at")),
                Rows.intOrNull(row.get("trino_max_concurrency")),
                Rows.intOrNull(row.get("trino_max_concurrency_per_account")),
                Rows.intOrNull(row.get("spark_max_concurrency")),
                Rows.intOrNull(row.get("spark_max_concurrency_per_account")),
                Rows.intOrNull(row.get("db_max_concurrency")),
                Rows.intOrNull(row.get("db_max_concurrency_per_account")));
    }

    /**
     * The API's limits object L. Null means 不限: a concurrency cap of 0 (the gateway skips caps that are not
     * positive) or a usage limit that is not set.
     */
    static Map<String, Object> limitsJson(ResourceGroup g)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("maxConcurrency", g.maxConcurrency() > 0 ? g.maxConcurrency() : null);
        m.put("maxConcurrencyPerAccount", g.maxConcurrencyPerAccount() > 0 ? g.maxConcurrencyPerAccount() : null);
        m.put("trinoMaxConcurrency", g.effectiveTrinoMaxConcurrency() > 0 ? g.effectiveTrinoMaxConcurrency() : null);
        m.put("trinoMaxConcurrencyPerAccount", g.effectiveTrinoMaxConcurrencyPerAccount() > 0 ? g.effectiveTrinoMaxConcurrencyPerAccount() : null);
        m.put("sparkMaxConcurrency", g.effectiveSparkMaxConcurrency() > 0 ? g.effectiveSparkMaxConcurrency() : null);
        m.put("sparkMaxConcurrencyPerAccount", g.effectiveSparkMaxConcurrencyPerAccount() > 0 ? g.effectiveSparkMaxConcurrencyPerAccount() : null);
        m.put("dbMaxConcurrency", g.effectiveDbMaxConcurrency() > 0 ? g.effectiveDbMaxConcurrency() : null);
        m.put("dbMaxConcurrencyPerAccount", g.effectiveDbMaxConcurrencyPerAccount() > 0 ? g.effectiveDbMaxConcurrencyPerAccount() : null);
        m.put("cpu1dSec", g.cpu1dSec());
        m.put("cpu7dSec", g.cpu7dSec());
        m.put("accountCpu1dSec", g.accountCpu1dSec());
        m.put("accountCpu7dSec", g.accountCpu7dSec());
        m.put("spark1dSec", g.spark1dSec());
        m.put("spark7dSec", g.spark7dSec());
        m.put("accountSpark1dSec", g.accountSpark1dSec());
        m.put("accountSpark7dSec", g.accountSpark7dSec());
        return m;
    }

    /** The API's resource group object RG. */
    static Map<String, Object> groupJson(ResourceGroup g)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", g.name());
        m.put("tenant", g.tenant());
        m.put("isDefault", g.isDefault());
        m.putAll(limitsJson(g));
        m.put("trinoMaxRunTimeSec", g.trinoMaxRunTimeSec());
        m.put("trinoMaxCpuTimeSec", g.trinoMaxCpuTimeSec());
        m.put("trinoMaxScanBytes", g.trinoMaxScanBytes());
        m.put("trinoMaxMemoryBytes", g.trinoMaxMemoryBytes());
        m.put("sparkMaxRunTimeSec", g.sparkMaxRunTimeSec());
        m.put("trinoGroup", g.trinoGroup());
        m.put("sparkPool", g.sparkPool());
        return m;
    }

    static Map<String, Object> ruleJson(Rule r)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("priority", r.priority());
        m.put("resourceGroup", r.resourceGroup());
        m.put("accounts", r.accounts());
        m.put("dataRoles", r.dataRoles());
        m.put("depts", r.depts());
        m.put("workloads", r.workloads());
        m.put("dataSources", r.dataSources());
        m.put("timeWindows", r.timeWindows());
        return m;
    }

    /** True when {@code SELECT 1 FROM table WHERE column = value} finds a row. Table and column are constants. */
    static boolean exists(Handle h, String table, String column, Object value)
    {
        return h.createQuery("SELECT 1 FROM " + table + " WHERE " + column + " = :v LIMIT 1")
                .bind("v", value)
                .mapTo(Integer.class)
                .findOne()
                .isPresent();
    }
}
