package io.uqp.console.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.console.SecretCrypto;
import io.uqp.console.auth.ConsoleUser;
import io.uqp.console.db.Rows;
import io.uqp.console.db.Sql;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import io.uqp.console.http.Request;
import io.uqp.console.http.Router;
import io.uqp.console.tenant.Tenants;
import io.uqp.console.validation.OneOf;
import io.uqp.console.validation.Validation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.jdbi.v3.core.Handle;
import org.jdbi.v3.core.Jdbi;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static io.uqp.console.http.Router.Access.ADMIN;
import static io.uqp.console.http.Router.Access.PLATFORM_ADMIN;

/**
 * 数据源: the cid catalogue the gateways read, plus encrypted connection credentials per usage (analytic / serving).
 * Reads show which credentials exist and their versions, never their values. Platform admins manage data sources;
 * tenant admins get a read-only list of cid, name and engine, to pick data sources in grouping rules.
 */
public final class DataSourceHandler
{
    private record CidInput(
            @NotBlank(message = "数据源编号不能为空")
            @Size(max = 64, message = "数据源编号最多 64 个字符")
            String cid) {}

    private record NewCidCheck(
            @Pattern(regexp = Validation.CID_REGEX, message = "数据源编号只能用字母、数字、下划线和短横线，最多 64 个字符")
            String cid) {}

    private record CatalogInput(
            @NotBlank(message = "每个 catalog 都要有名称（最多 128 个字符）")
            @Size(max = 128, message = "每个 catalog 都要有名称（最多 128 个字符）")
            String name,
            @Size(max = 128, message = "权限名最多 128 个字符")
            String permissionName) {}

    private record CatalogsOnly(
            List<@NotNull(message = "catalog 列表的每一项都要写成 {name, permissionName}") @Valid CatalogInput> catalogs) {}

    private record DataSourceInput(
            @NotBlank(message = "名称不能为空")
            @Size(max = 128, message = "名称最多 128 个字符")
            String name,
            @NotBlank(message = "引擎不能为空")
            @OneOf(value = {"TRINO", "SPARK", "MYSQL", "CLICKHOUSE", "DORIS"}, message = "引擎只能是 CLICKHOUSE、DORIS、MYSQL、SPARK、TRINO")
            String engine,
            List<@NotNull(message = "catalog 列表的每一项都要写成 {name, permissionName}") @Valid CatalogInput> catalogs,
            @Size(max = 64, message = "分析入口用的 Proxy 组最多 64 个字符")
            String adapterGroupAnalytic,
            @Size(max = 64, message = "在线入口用的 Proxy 组最多 64 个字符")
            String adapterGroupServing,
            @Size(max = 64, message = "在线入口用的 Trino Engine 最多 64 个字符")
            String trinoClusterServing,
            @NotBlank(message = "状态只能是 ACTIVE、INACTIVE")
            @OneOf(value = {"ACTIVE", "INACTIVE"}, message = "状态只能是 ACTIVE、INACTIVE")
            String status)
    {
        DataSourceInput
        {
            engine = engine == null ? null : engine.toUpperCase(Locale.ROOT);
            status = status == null ? null : status.toUpperCase(Locale.ROOT);
        }
    }

    private record UsageInput(
            @OneOf(value = {"analytic", "serving"}, message = "用途只能是 analytic、serving")
            String usage) {}

    private static final List<String> ALLOWED_JDBC_PREFIXES = List.of(
            "jdbc:mysql://",
            "jdbc:mariadb://",
            "jdbc:clickhouse://",
            "jdbc:ch://");

    /** Normalized (lowercase, no '_' or '-') dangerous JDBC parameters that enable RCE, local file read, or multi-statement injection. */
    private static final Set<String> DANGEROUS_JDBC_PARAMS = Set.of(
            "allowloadlocalinfile",
            "allowloadlocalinfileinpath",
            "allowurlinlocalinfile",
            "autodeserialize",
            "queryinterceptors",
            "statementinterceptors",
            "exceptioninterceptors",
            "connectionlifecycleinterceptors",
            "allowmultiqueries",
            "socketfactory",
            "localfile",
            "customhttpparams",
            "detectcustomcollations");

    private final Jdbi jdbi;
    private final AuditLog audit;
    private final SecretCrypto crypto;

    public DataSourceHandler(Jdbi jdbi, AuditLog audit, SecretCrypto crypto)
    {
        this.jdbi = jdbi;
        this.audit = audit;
        this.crypto = crypto;
    }

    public void register(Router router, Restorers restorers)
    {
        router.get("/api/v1/datasources", ADMIN, this::list)
                .post("/api/v1/datasources", PLATFORM_ADMIN, this::save)
                .put("/api/v1/datasources", PLATFORM_ADMIN, this::save)
                .put("/api/v1/datasources/{cid}/secret", PLATFORM_ADMIN, this::setSecret)
                .post("/api/v1/datasources/{cid}/secret", PLATFORM_ADMIN, this::setSecret);
        // A data source has no delete, so only changes of its catalogue entry can be undone (credentials never).
        restorers.registerPlatform("datasource", Set.of("UPDATE"), (h, user, cid, value) -> {
            ObjectNode body = value.deepCopy();
            body.put("cid", cid);
            body.remove("updatedAt");
            save(h, user, body);
        });
    }

    /**
     * {@code [{name, permissionName}]}: names are required and unique (case-insensitive, as the gateway looks catalogs
     * up in lower case); a missing permission name defaults to the catalog name.
     */
    static String parseCatalogs(String engine, JsonNode v)
    {
        ObjectNode wrapper = Json.MAPPER.createObjectNode();
        if (v != null) {
            wrapper.set("catalogs", v);
        }
        return encodeCatalogs(engine, Validation.bind(wrapper, CatalogsOnly.class).catalogs());
    }

    private static String encodeCatalogs(String engine, List<CatalogInput> catalogs)
    {
        ArrayNode out = Json.MAPPER.createArrayNode();
        if (catalogs == null) {
            return Json.write(out);
        }
        Set<String> seen = new HashSet<>();
        String firstPermissionName = null;
        for (CatalogInput item : catalogs) {
            if (!seen.add(item.name().toLowerCase(Locale.ROOT))) {
                throw ApiException.invalid("catalogs", "catalog " + item.name() + " 写了两次");
            }
            String permissionName = item.permissionName() == null ? item.name() : item.permissionName();
            if (firstPermissionName == null) {
                firstPermissionName = permissionName;
            }
            else if (!"TRINO".equalsIgnoreCase(engine) && !firstPermissionName.equals(permissionName)) {
                throw ApiException.invalid("catalogs", "同一个非 Trino 数据源的所有 catalog 别名必须使用相同的权限名，区分大小写");
            }
            ObjectNode entry = out.addObject();
            entry.put("name", item.name());
            entry.put("permissionName", permissionName);
        }
        return Json.write(out);
    }

    private Object list(Request req)
    {
        ConsoleUser user = req.user();
        if (!user.platformAdmin()) {
            return jdbi.withHandle(h -> {
                Map<String, Set<String>> grants = loadGrants(h);
                List<Map<String, Object>> rows = h.createQuery("SELECT cid, name, engine FROM uqp_datasource ORDER BY cid")
                        .mapToMap()
                        .map(Rows::camelize)
                        .list()
                        .stream()
                        .filter(r -> {
                            Set<String> allowed = grants.get(String.valueOf(r.get("cid")));
                            return allowed == null || allowed.isEmpty() || allowed.stream().anyMatch(user::canSee);
                        })
                        .toList();
                return Map.of("datasources", rows);
            });
        }
        return jdbi.withHandle(h -> {
            Map<String, Set<String>> grants = loadGrants(h);
            Map<String, List<Map<String, Object>>> secrets = new LinkedHashMap<>();
            h.createQuery("SELECT cid, usage_type, secret_version, key_version, updated_at FROM uqp_datasource_secret ORDER BY cid, usage_type")
                    .mapToMap()
                    .forEach(r -> {
                        Map<String, Object> s = new LinkedHashMap<>();
                        s.put("usage", r.get("usage_type"));
                        s.put("secretVersion", Rows.intOrNull(r.get("secret_version")));
                        s.put("keyVersion", Rows.intOrNull(r.get("key_version")));
                        s.put("updatedAt", Rows.instant(r.get("updated_at")));
                        secrets.computeIfAbsent(r.get("cid").toString(), _ -> new ArrayList<>()).add(s);
                    });
            List<Map<String, Object>> rows = h.createQuery("""
                            SELECT cid, name, engine, catalogs_json, adapter_group_analytic, adapter_group_serving,
                                   trino_cluster_serving, status, updated_at
                            FROM uqp_datasource ORDER BY cid
                            """)
                    .mapToMap()
                    .map(r -> {
                        String cid = r.get("cid").toString();
                        Map<String, Object> m = json(r);
                        m.put("secrets", secrets.getOrDefault(cid, List.of()));
                        m.put("authorizedTenants", List.copyOf(grants.getOrDefault(cid, Set.of())));
                        return m;
                    })
                    .list();
            return Map.of("datasources", rows);
        });
    }

    private static Map<String, Set<String>> loadGrants(Handle h)
    {
        Map<String, Set<String>> grants = new LinkedHashMap<>();
        if (!Sql.tableExists(h, "uqp_datasource_tenant_grant")) {
            return grants;
        }
        h.createQuery("SELECT cid, tenant FROM uqp_datasource_tenant_grant ORDER BY cid, tenant")
                .mapToMap()
                .forEach(r -> grants.computeIfAbsent(String.valueOf(r.get("cid")), _ -> new java.util.LinkedHashSet<>())
                        .add(String.valueOf(r.get("tenant"))));
        return grants;
    }

    static Map<String, Object> json(Map<String, Object> row)
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cid", row.get("cid"));
        m.put("name", row.get("name"));
        m.put("engine", row.get("engine"));
        m.put("catalogs", Rows.jsonArray(row.get("catalogs_json")));
        m.put("adapterGroupAnalytic", Rows.text(row.get("adapter_group_analytic")));
        m.put("adapterGroupServing", Rows.text(row.get("adapter_group_serving")));
        m.put("trinoClusterServing", Rows.text(row.get("trino_cluster_serving")));
        m.put("status", row.get("status"));
        if (row.containsKey("updated_at")) {
            m.put("updatedAt", Rows.instant(row.get("updated_at")));
        }
        return m;
    }

    private static Map<String, Object> defaults()
    {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", null);
        m.put("engine", null);
        m.put("catalogs", List.of());
        m.put("adapterGroupAnalytic", null);
        m.put("adapterGroupServing", null);
        m.put("trinoClusterServing", null);
        m.put("status", "ACTIVE");
        return m;
    }

    private Object save(Request req)
            throws IOException
    {
        JsonNode body = req.json();
        return jdbi.inTransaction(h -> save(h, req.user(), body));
    }

    Map<String, Object> save(Handle h, ConsoleUser user, JsonNode body)
    {
        user.requirePlatformAdmin("管理数据源");
        String cid = Validation.bind(body, CidInput.class).cid();
        Map<String, JsonNode> newSecrets = new LinkedHashMap<>();
        for (String usage : List.of("analytic", "serving")) {
            String key = usage + "Secret";
            JsonNode secret = body.get(key);
            if (secret != null && !secret.isNull()) {
                if (!secret.isObject()) {
                    throw ApiException.invalid(key, "连接凭据要写成一个 JSON 对象");
                }
                newSecrets.put(usage, secret);
            }
        }
        Map<String, Object> current = h.createQuery("SELECT * FROM uqp_datasource WHERE cid = :cid FOR UPDATE")
                .bind("cid", cid)
                .mapToMap()
                .findOne()
                .orElse(null);
        boolean creating = current == null;
        if (creating) {
            Validation.validate(new NewCidCheck(cid));
        }
        DataSourceInput in = Validation.merge(body, creating ? defaults() : json(current), DataSourceInput.class);
        newSecrets.forEach((usage, secret) -> validateSecret(usage + "Secret", in.engine(), secret));
        String catalogsJson = encodeCatalogs(in.engine(), in.catalogs());
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("cid", cid);
        row.put("name", in.name());
        row.put("engine", in.engine());
        row.put("catalogs_json", catalogsJson);
        row.put("adapter_group_analytic", in.adapterGroupAnalytic());
        row.put("adapter_group_serving", in.adapterGroupServing());
        row.put("trino_cluster_serving", in.trinoClusterServing());
        row.put("status", in.status());
        checkAdapterGroup(h, "adapterGroupAnalytic", in.adapterGroupAnalytic(), "analytic", in.engine());
        checkAdapterGroup(h, "adapterGroupServing", in.adapterGroupServing(), "serving", in.engine());
        if ("TRINO".equalsIgnoreCase(in.engine()) && (body.has("catalogs") || body.has("engine"))) {
            checkCatalogsFree(h, cid, catalogsJson);
        }
        if (in.trinoClusterServing() != null) {
            checkTrinoCluster(h, in.trinoClusterServing(), in.engine());
        }
        List<String> prevGrants = creating ? List.of() : List.copyOf(loadGrants(h).getOrDefault(cid, Set.of()));
        List<String> nextGrants = prevGrants;
        if (body.has("authorizedTenants")) {
            JsonNode gNode = body.get("authorizedTenants");
            if (gNode == null || gNode.isNull()) {
                nextGrants = List.of();
            }
            else if (!gNode.isArray()) {
                throw ApiException.invalid("authorizedTenants", "授权租户列表必须为字符串数组");
            }
            else {
                java.util.TreeSet<String> parsed = new java.util.TreeSet<>();
                for (JsonNode item : gNode) {
                    if (item == null || !item.isTextual() || item.asText().isBlank()) {
                        throw ApiException.invalid("authorizedTenants", "授权租户列表中包含空值");
                    }
                    String t = item.asText().trim();
                    Tenants.requireExists(h, t, "authorizedTenants");
                    parsed.add(t);
                }
                nextGrants = List.copyOf(parsed);
            }
        }
        if (creating) {
            Sql.insert(h, "uqp_datasource", row);
        }
        else {
            Sql.update(h, "uqp_datasource", row, Set.of("cid"));
            h.createUpdate("UPDATE uqp_datasource SET updated_at = CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC' WHERE cid = :cid")
                    .bind("cid", cid)
                    .execute();
        }
        if (body.has("authorizedTenants")) {
            h.createUpdate("DELETE FROM uqp_datasource_tenant_grant WHERE cid = :cid").bind("cid", cid).execute();
            for (String t : nextGrants) {
                h.createUpdate("INSERT INTO uqp_datasource_tenant_grant (cid, tenant) VALUES (:cid, :tenant)")
                        .bind("cid", cid)
                        .bind("tenant", t)
                        .execute();
            }
        }
        newSecrets.forEach((usage, secret) -> writeSecret(h, cid, usage, secret));

        // updated_at is set by the database, so it is left out of both sides of the change.
        Map<String, Object> before = creating ? null : json(current);
        if (before != null) {
            before.remove("updatedAt");
            before.put("authorizedTenants", prevGrants);
        }
        Map<String, Object> after = json(row);
        after.put("authorizedTenants", nextGrants);
        Map<String, Object> detail = AuditLog.change(before, after);
        if (!newSecrets.isEmpty()) {
            detail.put("credentialsSet", List.copyOf(newSecrets.keySet()));
        }
        audit.record(h, user.account(), creating ? "CREATE" : "UPDATE", "datasource", cid, detail);
        return Map.of("status", "ok", "cid", cid);
    }

    private Object setSecret(Request req)
            throws IOException
    {
        String cid = req.path("cid");
        JsonNode body = req.json();
        String usageRaw = Validation.bind(body, UsageInput.class).usage();
        String usage = usageRaw == null ? "analytic" : usageRaw.toLowerCase(Locale.ROOT);
        return jdbi.inTransaction(h -> {
            String engine = h.createQuery("SELECT engine FROM uqp_datasource WHERE cid = :cid FOR UPDATE")
                    .bind("cid", cid)
                    .mapTo(String.class)
                    .findOne()
                    .orElseThrow(() -> ApiException.notFound("数据源 " + cid + " 不存在"));
            validateSecret("jdbcUrl", engine, body);
            int version = writeSecret(h, cid, usage, body);
            List<String> keys = new ArrayList<>();
            body.fieldNames().forEachRemaining(keys::add);
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("usage", usage);
            detail.put("fields", keys);
            detail.put("secretVersion", version);
            audit.record(h, req.operator(), "SET_SECRET", "datasource", cid, detail);
            return Map.of("status", "ok", "cid", cid, "usage", usage);
        });
    }

    /** Validates stored credential URLs before encrypting so dangerous JDBC parameters cannot be injected. */
    static void validateSecret(String field, String engine, JsonNode secret)
    {
        if (secret == null || !secret.isObject()) {
            throw ApiException.invalid(field, "连接凭据要写成一个 JSON 对象");
        }
        if (secret.has("jdbcUrl") && !secret.get("jdbcUrl").isNull()) {
            JsonNode urlNode = secret.get("jdbcUrl");
            if (!urlNode.isTextual()) {
                throw ApiException.invalid(field, "jdbcUrl 必须为字符串");
            }
            String url = urlNode.asText().trim();
            if (!url.isEmpty()) {
                if ("SPARK".equalsIgnoreCase(engine) && url.toLowerCase(Locale.ROOT).startsWith("sc://")) {
                    validateSparkConnectUrl(field, url);
                }
                else {
                    validateJdbcUrl(field, url);
                }
            }
        }
    }

    private static void validateSparkConnectUrl(String field, String url)
    {
        if (url.length() > 2048 || containsControlChars(url)) {
            throw ApiException.invalid(field, "Spark Connect 地址格式不合法");
        }
        try {
            URI uri = URI.create(url);
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                throw ApiException.invalid(field, "Spark Connect 地址缺少主机名");
            }
        }
        catch (IllegalArgumentException e) {
            throw ApiException.invalid(field, "Spark Connect 地址格式不合法");
        }
    }

    /**
     * Allows only {@code jdbc:mysql://}, {@code jdbc:mariadb://}, {@code jdbc:clickhouse://}, {@code jdbc:ch://}
     * and rejects dangerous JDBC parameters (case-insensitive, URL-decoded, and property-list syntax).
     */
    static void validateJdbcUrl(String field, String rawUrl)
    {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw ApiException.invalid(field, "JDBC 地址不能为空");
        }
        String url = rawUrl.trim();
        if (url.length() > 2048 || containsControlChars(url)) {
            throw ApiException.invalid(field, "JDBC 地址长度超限或包含非法控制字符");
        }
        String lower = url.toLowerCase(Locale.ROOT);
        String matchedPrefix = null;
        for (String prefix : ALLOWED_JDBC_PREFIXES) {
            if (lower.startsWith(prefix)) {
                matchedPrefix = prefix;
                break;
            }
        }
        if (matchedPrefix == null) {
            throw ApiException.invalid(field, "JDBC 地址仅允许 jdbc:mysql://、jdbc:mariadb://、jdbc:clickhouse:// 或 jdbc:ch:// 协议");
        }
        String rest = url.substring(matchedPrefix.length());
        int qIdx = rest.indexOf('?');
        String authorityAndPath = qIdx >= 0 ? rest.substring(0, qIdx) : rest;
        String query = qIdx >= 0 ? rest.substring(qIdx + 1) : "";

        int slashIdx = authorityAndPath.indexOf('/');
        String authority = slashIdx >= 0 ? authorityAndPath.substring(0, slashIdx) : authorityAndPath;
        String path = slashIdx >= 0 ? authorityAndPath.substring(slashIdx) : "";
        if (authority.isBlank()) {
            throw ApiException.invalid(field, "JDBC 地址缺少主机名");
        }
        // Reject MySQL Connector/J address-property list syntax such as jdbc:mysql://(host=x,autoDeserialize=true)/db
        if (authority.indexOf('(') >= 0 || authority.indexOf(')') >= 0 || authority.indexOf('=') >= 0) {
            throw ApiException.invalid(field, "JDBC 地址主机部分不允许内嵌连接属性语法");
        }

        // Check query parameters (both '&' and ';' separated) as well as any ';' matrix parameters in the path.
        if (!query.isEmpty()) {
            checkJdbcParamSegment(field, query);
        }
        int semiInPath = path.indexOf(';');
        if (semiInPath >= 0) {
            checkJdbcParamSegment(field, path.substring(semiInPath + 1));
        }
    }

    private static void checkJdbcParamSegment(String field, String segment)
    {
        for (String pair : segment.split("[&;]")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String rawKey = eq >= 0 ? pair.substring(0, eq) : pair;
            String decodedKey;
            try {
                decodedKey = URLDecoder.decode(rawKey, StandardCharsets.UTF_8);
            }
            catch (IllegalArgumentException e) {
                throw ApiException.invalid(field, "JDBC 参数编码不合法");
            }
            // Reject double-encoding tricks like %2561utoDeserialize
            if (decodedKey.indexOf('%') >= 0) {
                throw ApiException.invalid(field, "JDBC 参数名不允许嵌套百分号编码");
            }
            String compact = decodedKey.trim().toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
            if (DANGEROUS_JDBC_PARAMS.contains(compact)) {
                throw ApiException.invalid(field, "JDBC 地址包含禁止的高危参数：" + decodedKey.trim());
            }
        }
    }

    private static boolean containsControlChars(String s)
    {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return true;
            }
        }
        return false;
    }

    /** Encrypts the whole credential object with the active master key; returns the new secret version. */
    private int writeSecret(Handle h, String cid, String usage, JsonNode secret)
    {
        int keyVersion = crypto.activeKeyVersion();
        byte[] ciphertext = crypto.encrypt(Json.write(secret), keyVersion);
        int updated = h.createUpdate("""
                        UPDATE uqp_datasource_secret
                        SET key_version = :kv, secret_version = secret_version + 1, ciphertext = :ct,
                            updated_at = CURRENT_TIMESTAMP(3) AT TIME ZONE 'UTC'
                        WHERE cid = :cid AND usage_type = :usage
                        """)
                .bind("kv", keyVersion)
                .bind("ct", ciphertext)
                .bind("cid", cid)
                .bind("usage", usage)
                .execute();
        if (updated == 0) {
            h.createUpdate("""
                            INSERT INTO uqp_datasource_secret (cid, usage_type, key_version, secret_version, ciphertext)
                            VALUES (:cid, :usage, :kv, 1, :ct)
                            """)
                    .bind("cid", cid)
                    .bind("usage", usage)
                    .bind("kv", keyVersion)
                    .bind("ct", ciphertext)
                    .execute();
        }
        return h.createQuery("SELECT secret_version FROM uqp_datasource_secret WHERE cid = :cid AND usage_type = :usage")
                .bind("cid", cid)
                .bind("usage", usage)
                .mapTo(Integer.class)
                .one();
    }

    /**
     * The website entry sends a Trino data source's queries straight to this backend, so it must be a Trino data source
     * and a registered backend (trino-gateway's {@code gateway_backend}; not checked before the gateway created it).
     */
    static void checkTrinoCluster(Handle h, String cluster, String engine)
    {
        if (!"TRINO".equalsIgnoreCase(engine)) {
            throw ApiException.invalid("trinoClusterServing", "只有 Trino 数据源才填在线入口用的 Trino Engine；扩展库请选在线入口用的 Proxy 组");
        }
        if (Sql.tableExists(h, "gateway_backend") && !Governance.exists(h, "gateway_backend", "name", cluster)) {
            throw ApiException.invalid("trinoClusterServing", "没有名为 " + cluster + " 的 Trino Engine，请填「资源池管理」页面里的 Trino Engine 名称");
        }
    }

    private static void checkAdapterGroup(Handle h, String field, String name, String entry, String engine)
    {
        if (name == null) {
            return;
        }
        if ("TRINO".equals(engine)) {
            throw ApiException.invalid(field, "Trino 直接路由到 Trino Engine，请清空 Proxy 组");
        }
        Map<String, Object> group = h.createQuery("SELECT entry, kind FROM uqp_adapter_group WHERE name = :name")
                .bind("name", name)
                .mapToMap()
                .findOne()
                .orElseThrow(() -> ApiException.invalid(field, "Proxy 组 " + name + " 不存在"));
        if (!entry.equalsIgnoreCase(Rows.text(group.get("entry")))) {
            throw ApiException.invalid(field, "Proxy 组 " + name + " 的入口不匹配，这里要选" + ("serving".equals(entry) ? "在线入口" : "分析入口") + "的 Proxy 组");
        }
        String expectedKind = "SPARK".equals(engine) ? "SPARK" : "DB";
        if (!expectedKind.equalsIgnoreCase(Rows.text(group.get("kind")))) {
            throw ApiException.invalid(field, engine + " 数据源需要 " + expectedKind + " 类型的 Proxy 组，请更换 " + name);
        }
    }

    /** Only Trino registrations participate in catalog routing, including names reserved by paused clusters. */
    private static void checkCatalogsFree(Handle h, String cid, String catalogsJson)
    {
        Set<String> mine = new HashSet<>();
        Rows.jsonArray(catalogsJson).forEach(c -> mine.add(c.path("name").asText().trim().toLowerCase(Locale.ROOT)));
        if (mine.isEmpty()) {
            return;
        }
        h.createQuery("SELECT cid, catalogs_json FROM uqp_datasource WHERE cid <> :cid AND UPPER(TRIM(engine)) = 'TRINO' ORDER BY cid")
                .bind("cid", cid)
                .mapToMap()
                .forEach(r -> Rows.jsonArray(r.get("catalogs_json")).forEach(c -> {
                    String name = c.path("name").asText().trim();
                    if (mine.contains(name.toLowerCase(Locale.ROOT))) {
                        throw ApiException.invalid("catalogs", "catalog " + name + " 已经属于数据源 " + r.get("cid") + "；一个 catalog 只能属于一个数据源");
                    }
                }));
    }
}
