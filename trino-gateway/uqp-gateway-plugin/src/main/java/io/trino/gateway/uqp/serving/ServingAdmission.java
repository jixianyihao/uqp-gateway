/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.gateway.uqp.serving;

import io.trino.gateway.uqp.config.UqpModels.AdapterGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.EngineType;
import io.trino.gateway.uqp.config.UqpModels.ServingDataSource;
import io.trino.gateway.uqp.config.UqpModels.ServingGuardRule;
import io.trino.gateway.uqp.config.UqpModels.ServingSnapshot;
import io.trino.gateway.uqp.policy.LexicalReadOnlyGuard;
import io.trino.gateway.uqp.policy.LexicalReadOnlyGuard.GuardResult;
import io.trino.gateway.uqp.policy.TrinoSqlAnalyzer;
import io.trino.gateway.uqp.policy.TrinoSqlAnalyzer.AnalysisResult;
import io.trino.gateway.uqp.policy.TrinoSqlAnalyzer.RawTableRef;
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery;
import io.trino.gateway.uqp.routing.HeadlessAdapterDiscovery.AdapterInstance;
import jakarta.annotation.Nullable;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static java.util.Objects.requireNonNull;

/**
 * Admission of a website query (LLD 2.7 item 1), the same for the Trino protocol and the website's own JSON API:
 * the account's data-source allowlist, the lexical read-only check, the (cid, SERVING) guard rule and the backend.
 * No config database, no Redis and no SQL parsing service: everything comes from the serving snapshot.
 */
public final class ServingAdmission
{
    /** Used only when the snapshot has neither a rule for the data source nor a {@code *} rule (the console keeps one). */
    static final ServingGuardRule DEFAULT_GUARD_RULE = new ServingGuardRule(60, null, null, null);

    /**
     * Where an admitted query runs: an instance of an adapter group, or a Trino cluster.
     */
    public record Target(String routingGroup, String baseUrl, @Nullable AdapterGroupMeta adapterGroup, @Nullable String trinoCluster)
    {
        public Target
        {
            requireNonNull(routingGroup, "routingGroup is null");
            requireNonNull(baseUrl, "baseUrl is null");
        }

        public boolean isTrino()
        {
            return trinoCluster != null;
        }

        /** The adapter group or the Trino cluster, as the audit's forwardGroup. */
        public String forwardGroup()
        {
            return adapterGroup != null ? adapterGroup.name() : trinoCluster;
        }
    }

    public record Admitted(String cid, ServingDataSource datasource, ServingGuardRule guardRule, Target target) {}

    /**
     * A refused website query: its audit stage (LLD 4.2), a reason code, the HTTP status of the JSON API (LLD 4.1) and,
     * for the Trino protocol, the Trino error to answer with ({@code errorName} null: answer with the HTTP status).
     */
    public static final class Refusal
            extends RuntimeException
    {
        private final String stage;
        private final String reason;
        private final int httpStatus;
        @Nullable
        private final String errorName;
        private final int errorCode;

        Refusal(String stage, String reason, int httpStatus, @Nullable String errorName, int errorCode, String message)
        {
            super(message);
            this.stage = stage;
            this.reason = reason;
            this.httpStatus = httpStatus;
            this.errorName = errorName;
            this.errorCode = errorCode;
        }

        public String stage()
        {
            return stage;
        }

        public String reason()
        {
            return reason;
        }

        public int httpStatus()
        {
            return httpStatus;
        }

        public Optional<String> errorName()
        {
            return Optional.ofNullable(errorName);
        }

        public int errorCode()
        {
            return errorCode;
        }
    }

    private ServingAdmission() {}

    /**
     * Admits a query of {@code account} on data source {@code cid}, or throws {@link Refusal}.
     * {@code sessionCatalog} and {@code sessionSchema} are the Trino session's, used to read the SQL of a Trino data source.
     */
    public static Admitted admit(
            ServingSnapshot snapshot,
            String account,
            @Nullable String cid,
            String sql,
            @Nullable String sessionCatalog,
            @Nullable String sessionSchema,
            HeadlessAdapterDiscovery discovery)
    {
        return admit(snapshot, account, cid, sql, sessionCatalog, sessionSchema, discovery, null, 65_536);
    }

    public static Admitted admit(
            ServingSnapshot snapshot,
            String account,
            @Nullable String cid,
            String sql,
            @Nullable String sessionCatalog,
            @Nullable String sessionSchema,
            HeadlessAdapterDiscovery discovery,
            @Nullable String sqlHash,
            int maxCacheSqlChars)
    {
        if (cid == null || cid.isBlank()) {
            throw new Refusal("PARSE", "INVALID_CID", 400, "CATALOG_NOT_FOUND", 44,
                    "网站入口需要指明数据源：请求头 X-Uqp-Data-Source 写数据源编号，或 catalog 写成 c<编号>");
        }
        ServingDataSource datasource = snapshot.datasources().get(cid);
        if (datasource == null) {
            throw new Refusal("PARSE", "INVALID_CID", 400, "CATALOG_NOT_FOUND", 44, "数据源 cid=" + cid + " 没有开放给网站入口");
        }
        // LLD 2.7: only the data sources the console granted to this account
        if (!snapshot.servingGrants().getOrDefault(account, Set.of()).contains(cid)) {
            throw new Refusal("PERMISSION", "DATASOURCE_DENIED", 403, "PERMISSION_DENIED", 4, "服务账号 " + account + " 没有数据源 cid=" + cid + " 的使用权限");
        }
        GuardResult readOnly = LexicalReadOnlyGuard.checkReadOnly(sql);
        if (!readOnly.allowed()) {
            throw new Refusal("PARSE", "READ_ONLY_MODE", 400, "NOT_SUPPORTED", 13, readOnly.reason());
        }
        if (datasource.engine() == EngineType.TRINO) {
            // Trino has no read-only database account behind it, so its SQL must also parse as a read-only statement
            AnalysisResult parsed = TrinoSqlAnalyzer.analyzeCached(sql, sessionCatalog, sessionSchema, sqlHash, maxCacheSqlChars);
            if (!parsed.ok()) {
                boolean syntax = "SYNTAX_ERROR".equals(parsed.errorCode());
                throw new Refusal("PARSE", syntax ? "SQL_SYNTAX_ERROR" : parsed.errorCode(), 400, syntax ? "SYNTAX_ERROR" : "NOT_SUPPORTED", syntax ? 1 : 13, parsed.errorMessage());
            }
            if (!parsed.readOnly()) {
                throw new Refusal("PARSE", "READ_ONLY_MODE", 400, "NOT_SUPPORTED", 13, "网站入口只允许只读查询");
            }
            if (parsed.useInfo() != null) {
                throw new Refusal("PARSE", "UNSUPPORTED_STATEMENT", 400, "NOT_SUPPORTED", 13,
                        "在线入口不支持 " + parsed.statementType() + " 语句");
            }
            // Fail closed on Trino catalog boundary: an empty catalog list permits no non-system catalog access
            Set<String> allowedCatalogs = datasource.catalogs();
            if (sessionCatalog != null && !sessionCatalog.isBlank() && !"system".equalsIgnoreCase(sessionCatalog)) {
                String sessionCat = sessionCatalog.toLowerCase(Locale.ENGLISH);
                if (!allowedCatalogs.contains(sessionCat)) {
                    throw new Refusal("PERMISSION", "CROSS_DATASOURCE", 403, "PERMISSION_DENIED", 4,
                            "网站入口数据源 cid=" + cid + " 不允许访问 catalog " + sessionCatalog);
                }
            }
            for (RawTableRef ref : parsed.tables()) {
                String cat = ref.catalog() == null ? "" : ref.catalog().toLowerCase(Locale.ENGLISH);
                if ("system".equals(cat)) {
                    continue;
                }
                if (!allowedCatalogs.contains(cat)) {
                    throw new Refusal("PERMISSION", "CROSS_DATASOURCE", 403, "PERMISSION_DENIED", 4,
                            "网站入口数据源 cid=" + cid + " 不允许访问 catalog " + ref.catalog());
                }
            }
            for (String targetCat : parsed.targetCatalogs()) {
                String cat = targetCat == null ? "" : targetCat.toLowerCase(Locale.ENGLISH);
                if ("system".equals(cat)) {
                    continue;
                }
                if (!allowedCatalogs.contains(cat)) {
                    throw new Refusal("PERMISSION", "CROSS_DATASOURCE", 403, "PERMISSION_DENIED", 4,
                            "网站入口数据源 cid=" + cid + " 不允许访问 catalog " + targetCat);
                }
            }
        }
        ServingGuardRule guardRule = guardRule(snapshot, cid);
        return new Admitted(cid, datasource, guardRule, target(snapshot, datasource, cid, discovery));
    }

    /**
     * The data source's rule, else the {@code *} rule, else {@link #DEFAULT_GUARD_RULE}. The console has already folded
     * the SERVING row over the any-workload row and the adapter group's per-instance cap into each rule.
     */
    static ServingGuardRule guardRule(ServingSnapshot snapshot, String cid)
    {
        ServingGuardRule rule = snapshot.guardRules().get(cid);
        if (rule == null) {
            rule = snapshot.guardRules().get("*");
        }
        return rule != null ? rule : DEFAULT_GUARD_RULE;
    }

    /**
     * The guard rule as session properties: Trino gets only its run-time limit (it refuses unknown properties);
     * Spark gets no row or byte cap; database adapters get the caps the rule sets.
     */
    public static Map<String, String> sessionLimits(EngineType engine, ServingGuardRule rule, int runTimeSec)
    {
        Map<String, String> limits = new LinkedHashMap<>();
        limits.put("query_max_run_time", runTimeSec + "s");
        if (engine == EngineType.TRINO) {
            return limits;
        }
        if (engine != EngineType.SPARK) {
            if (rule.maxRows() != null) {
                limits.put("uqp_max_result_rows", String.valueOf(rule.maxRows()));
            }
            if (rule.maxBytes() != null) {
                limits.put("uqp_max_result_bytes", String.valueOf(rule.maxBytes()));
            }
        }
        if (rule.maxConcurrencyPerInstance() != null) {
            limits.put("uqp_max_concurrency_per_instance", String.valueOf(rule.maxConcurrencyPerInstance()));
        }
        return limits;
    }

    private static Target target(ServingSnapshot snapshot, ServingDataSource datasource, String cid, HeadlessAdapterDiscovery discovery)
    {
        if (datasource.engine() == EngineType.TRINO) {
            String url = snapshot.trinoBackends().get(datasource.trinoCluster());
            if (url == null) {
                throw new Refusal("FORWARD", "TARGET_NOT_CONFIGURED", 503, null, 0, "数据源 cid=" + cid + " 的 Trino 集群没有登记");
            }
            return new Target("uqp-serving-trino:" + datasource.trinoCluster(), url, null, datasource.trinoCluster());
        }
        AdapterGroupMeta group = snapshot.adapterGroups().get(datasource.adapterGroup());
        if (group == null || !group.servesEntry("serving") || !group.supports(datasource.engine())) {
            throw new Refusal("FORWARD", "TARGET_NOT_CONFIGURED", 503, null, 0, "数据源 cid=" + cid + " 没有匹配引擎和网站入口的 Adapter 组");
        }
        // Never blocks: a group without a healthy instance answers at once and is looked up again in the background
        Optional<AdapterInstance> instance = discovery.selectHealthyInstance(group);
        if (instance.isEmpty()) {
            throw new Refusal("FORWARD", "NO_HEALTHY_ADAPTER", 503, null, 0, "Adapter 组 " + group.name() + " 暂时没有健康实例，请稍后重试");
        }
        return new Target("uqp-adapter:" + group.name(), instance.get().baseUrl(), group, null);
    }
}
