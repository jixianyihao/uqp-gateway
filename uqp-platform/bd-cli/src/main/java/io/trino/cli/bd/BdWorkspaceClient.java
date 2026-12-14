package io.trino.cli.bd;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.trino.cli.ClientOptions;
import io.trino.client.uri.HttpClientFactory;
import io.trino.client.uri.TrinoUri;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static io.trino.client.UserAgentBuilder.createUserAgent;

/** Only the explicitly configured Workspace origin may receive the personal access token. */
final class BdWorkspaceClient
        implements AutoCloseable
{
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
    private static final MediaType JSON_MEDIA = MediaType.get("application/json; charset=utf-8");
    private static final Map<Integer, String> ERRORS = Map.of(
            400, "请检查查询名称、SQL 和数据源，多个 catalog 时请明确指定 --catalog",
            401, "个人登录凭证无效或已过期",
            403, "没有访问权限",
            404, "未找到查询或工作台接口",
            409, "保存冲突，请检查请求标识和数据源");
    private final HttpUrl queries;
    private final OkHttpClient client;

    BdWorkspaceClient(List<String> args)
    {
        URI origin = workspaceOrigin();
        queries = HttpUrl.get(origin).newBuilder().encodedPath("/ws/api/v1/cli/queries").build();
        ClientOptions options = BdCli.clientOptions(args);
        if (options.insecure) {
            throw new IllegalArgumentException("工作台连接必须验证 HTTPS 证书，请配置 BD_CLI_CA_FILE");
        }
        BdCli.connectionDefaults(options);
        String token = options.accessToken.filter(value -> !value.isBlank())
                .orElseThrow(() -> new IllegalArgumentException("工作台需要个人登录凭证，请配置 BD_CLI_TOKEN"));

        // Do not copy gateway URL parameters, arbitrary headers, client certificates or other auth schemes.
        TrinoUri.Builder connection = TrinoUri.builder().setUri(origin).setAccessToken(token);
        options.truststorePath.ifPresent(connection::setSslTrustStorePath);
        options.truststorePassword.ifPresent(connection::setSslTrustStorePassword);
        options.truststoreType.ifPresent(connection::setSslTrustStoreType);
        if (options.useSystemTruststore) {
            connection.setSslUseSystemTrustStore(true);
        }
        OkHttpClient.Builder http = HttpClientFactory.toHttpClientBuilder(connection.build(), createUserAgent("bd-cli"))
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .callTimeout(30, TimeUnit.SECONDS);
        if (options.truststorePath.isEmpty() && !options.useSystemTruststore) {
            try {
                X509ExtendedTrustManager tm = BdTlsSupport.mergedTrustManager(BdTlsSupport.platformAuthorities());
                SSLContext ssl = SSLContext.getInstance("TLS");
                ssl.init(null, new TrustManager[] {tm}, null);
                http.sslSocketFactory(ssl.getSocketFactory(), tm);
            }
            catch (IOException | GeneralSecurityException e) {
                throw new IllegalArgumentException("无法加载内部 CA 证书：" + e.getMessage(), e);
            }
        }
        client = http.build();
    }

    private static URI workspaceOrigin()
    {
        String configured = BdEnv.get(BdEnv.WORKSPACE_URL)
                .orElseThrow(() -> new IllegalArgumentException("请先配置 BD_CLI_WORKSPACE_URL，或用 --local 选择本地书签"));
        try {
            URI uri = URI.create(configured);
            if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && !uri.getRawAuthority().endsWith(":") && uri.getPort() != 0 && uri.getPort() <= 65535
                    && (uri.getRawPath().isEmpty() || uri.getRawPath().equals("/"))) {
                return uri.resolve("/");
            }
        }
        catch (IllegalArgumentException ignored) {
            // A malformed URL may itself contain credentials. Never echo its value.
        }
        throw new IllegalArgumentException("BD_CLI_WORKSPACE_URL 必须是 https://主机[:端口]，不能带用户名、路径或查询参数");
    }

    ObjectNode save(BdHistoryStore.SavedQuery query, Optional<String> requestId)
            throws IOException
    {
        ObjectNode body = JSON.createObjectNode()
                .put("name", query.name)
                .put("description", query.description == null ? "" : query.description)
                .put("sql", query.sql);
        // Old history can contain the catalog as a placeholder when the local directory was cold.
        if (query.cid != null && !query.cid.isBlank() && !query.cid.equalsIgnoreCase(query.catalog)) {
            body.put("cid", query.cid);
        }
        if (query.catalog != null && !query.catalog.isBlank()) {
            body.put("catalog", query.catalog);
        }
        if (!body.has("cid") && !body.has("catalog")) {
            throw new IllegalArgumentException("保存到工作台需要数据源，请指定 --catalog 或 --cid");
        }
        if (query.schema != null && !query.schema.isBlank()) {
            body.put("schema", query.schema);
        }
        if (query.tags != null) {
            ArrayNode tags = body.putArray("tags");
            Arrays.stream(query.tags.split(",")).map(String::strip).filter(tag -> !tag.isEmpty()).distinct().forEach(tags::add);
        }
        Request.Builder post = new Request.Builder().url(queries)
                .post(RequestBody.create(JSON.writeValueAsBytes(body), JSON_MEDIA));
        requestId.ifPresent(key -> {
            if (!key.matches("[a-zA-Z0-9._:-]{1,128}")) {
                throw new IllegalArgumentException("--request-id 只能包含 1 到 128 个英文字母、数字和 . _ : -");
            }
            post.header("Idempotency-Key", key);
        });
        return metadata(send(post.build()));
    }

    ObjectNode list()
            throws IOException
    {
        JsonNode entries = send(new Request.Builder().url(queries).build()).path("queries");
        if (!entries.isArray()) {
            throw new IOException("工作台返回了无效的查询列表");
        }
        ObjectNode result = JSON.createObjectNode();
        ArrayNode list = result.putArray("queries");
        for (JsonNode entry : entries) {
            list.add(metadata(entry));
        }
        return result;
    }

    ObjectNode get(String id, boolean includeSql)
            throws IOException
    {
        JsonNode query = fetch(id);
        ObjectNode result = metadata(query);
        if (includeSql) {
            result.put("sql", query.path("sql").asText(""));
        }
        return result;
    }

    /** Match a name only when unambiguous. Always fetch the latest SQL by ID, never run list data. */
    BdHistoryStore.SavedQuery latest(String nameOrId)
            throws IOException
    {
        JsonNode result = fetch(resolveId(nameOrId));
        String engine = result.path("engine").asText("").trim();
        if (!engine.isEmpty() && !"TRINO".equalsIgnoreCase(engine)) {
            throw new IOException("该工作台查询引擎为 " + engine + "，bd-cli 仅支持运行 TRINO 分析查询");
        }
        BdHistoryStore.SavedQuery query = new BdHistoryStore.SavedQuery();
        query.sql = result.path("sql").asText("");
        query.cid = result.path("cid").asText("");
        query.catalog = result.path("catalog").asText("");
        query.schema = Optional.of(result.path("schema").asText("")).filter(value -> !value.isBlank()).orElse(null);
        if (query.sql.isBlank() || query.cid.isBlank() || query.catalog.isBlank()) {
            throw new IOException("工作台查询缺少 SQL、cid 或 catalog，无法确定执行目标");
        }
        return query;
    }

    private String resolveId(String nameOrId)
            throws IOException
    {
        // WorkspaceStore creates qry- followed by 12 hex digits. Do not mistake names such as qry-daily for IDs.
        if (nameOrId.matches("qry-[0-9a-f]{12}")) {
            return nameOrId;
        }
        String id = null;
        int matches = 0;
        for (JsonNode entry : list().path("queries")) {
            if (nameOrId.equals(entry.path("id").asText())) {
                return nameOrId;
            }
            if (nameOrId.equals(entry.path("name").asText())) {
                id = entry.path("id").asText();
                matches++;
            }
        }
        if (matches == 0) {
            throw new IllegalArgumentException("工作台没有找到该查询，请用 workspace list 查看可用查询");
        }
        if (matches > 1) {
            throw new IllegalArgumentException("工作台存在同名查询，请用 workspace list 查看后按查询 ID 运行");
        }
        return id;
    }

    private JsonNode fetch(String id)
            throws IOException
    {
        validateId(id);
        JsonNode result = send(new Request.Builder().url(queries.newBuilder().addPathSegment(id).build()).build());
        if (!id.equals(result.path("id").asText())) {
            throw new IOException("工作台返回的查询 ID 不一致");
        }
        return result;
    }

    private static void validateId(String id)
    {
        if (!id.matches("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")) {
            throw new IllegalArgumentException("无效的工作台查询 ID");
        }
    }

    /** Allow-list public output. A full saved query also contains SQL and version history. */
    private ObjectNode metadata(JsonNode query)
            throws IOException
    {
        String id = query.path("id").asText("");
        validateId(id);
        if (query.path("name").asText("").isBlank()) {
            throw new IOException("工作台返回了无效的查询名称");
        }
        ObjectNode result = JSON.createObjectNode().put("target", "workspace");
        for (String field : List.of("id", "name", "tenantId", "owner", "source", "cid", "catalog", "schema")) {
            if (query.path(field).isValueNode()) {
                result.set(field, query.get(field));
            }
        }
        return result.put("url", queries.newBuilder().encodedPath("/").fragment("/queries?id=" + id).build().toString());
    }

    private JsonNode send(Request request)
            throws IOException
    {
        try (Response response = client.newCall(request).execute()) {
            if (response.code() != 200 && !(request.method().equals("POST") && response.code() == 201)) {
                // Neither a proxy error page nor a server's error text is safe to echo in CLI logs.
                String reason = ERRORS.getOrDefault(response.code(), "请检查工作台地址与服务状态");
                throw new IOException("工作台请求失败（HTTP " + response.code() + "）：" + reason);
            }
            try (InputStream stream = response.body().byteStream()) {
                byte[] bytes = stream.readNBytes(MAX_RESPONSE_BYTES + 1);
                if (bytes.length > MAX_RESPONSE_BYTES) {
                    throw new IOException("工作台响应超过大小限制");
                }
                JsonNode result = JSON.readTree(bytes);
                if (result == null || !result.isObject()) {
                    throw new IOException("工作台响应格式错误");
                }
                return result;
            }
            catch (JsonProcessingException ignored) {
                throw new IOException("工作台没有返回有效 JSON");
            }
        }
    }

    @Override
    public void close()
    {
        client.dispatcher().executorService().shutdown();
        client.connectionPool().evictAll();
    }
}
