package io.uqp.workspace.domain.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceConfig.JupyterConfig;
import io.uqp.workspace.WorkspaceJson;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Real JupyterLab / JupyterHub REST API + WebSocket Kernel Channels client.
 * Manages real Python / PySpark interactive compute instances (connected to Spark Connect & Trino Gateway)
 * from inside {@code uqp-workspace}'s Notebooks workbench.
 */
public final class JupyterInstanceClient
{
    private static final Logger log = LoggerFactory.getLogger(JupyterInstanceClient.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private static final int MAX_OUTPUT_CHARS = 1024 * 1024;
    private static final long MIN_EXEC_TIMEOUT_MS = 5_000L;
    private static final long MAX_EXEC_TIMEOUT_MS = 300_000L;

    private final JupyterConfig config;
    private final HttpClient http;
    private final ConcurrentHashMap<String, String> labKernelByAccount = new ConcurrentHashMap<>();

    public JupyterInstanceClient(JupyterConfig config, HttpClient http)
    {
        this.config = config == null ? JupyterConfig.DISABLED : config;
        this.http = http;
    }

    public boolean isEnabled()
    {
        return config.enabled();
    }

    public Map<String, Object> status(String tenant, String account)
    {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", isEnabled());
        out.put("mode", config.mode());
        out.put("tenant", tenant);
        out.put("account", account);
        out.put("publicUrl", launchUrl(account));
        if (!isEnabled()) {
            out.put("healthy", false);
            out.put("state", "DISABLED");
            out.put("kernels", List.of());
            out.put("files", List.of());
            return out;
        }
        try {
            if (config.isHub()) {
                if (account == null || account.isBlank()) {
                    throw WorkspaceApiException.badRequest("INVALID_ACCOUNT", "JupyterHub 模式缺少用户账号");
                }
                HttpResponse<String> resp = send("GET", "/hub/api/users/" + encode(account), null);
                int code = resp.statusCode();
                if (code == 404) {
                    out.put("healthy", true);
                    out.put("state", "STOPPED");
                    out.put("userProvisioned", false);
                    out.put("kernels", List.of());
                    out.put("files", List.of());
                    return out;
                }
                if (code == 401 || code == 403) {
                    out.put("healthy", false);
                    out.put("state", "ERROR");
                    out.put("error", "JupyterHub API 鉴权失败（HTTP " + code + "），请核对 UQP_JUPYTER_TOKEN 及其 RBAC 作用域（admin:users、servers、access:servers）");
                    out.put("kernels", List.of());
                    out.put("files", List.of());
                    return out;
                }
                if (code < 200 || code >= 300) {
                    out.put("healthy", false);
                    out.put("state", "ERROR");
                    out.put("error", "查询 JupyterHub 用户状态失败（HTTP " + code + "）");
                    out.put("kernels", List.of());
                    out.put("files", List.of());
                    return out;
                }
                JsonNode userNode = WorkspaceJson.tryParse(resp.body());
                String state = resolveHubServerState(userNode);
                boolean running = "RUNNING".equals(state);
                out.put("healthy", true);
                out.put("state", state);
                out.put("userProvisioned", true);
                out.put("kernels", running ? listKernels(account) : List.of());
                out.put("files", running ? listFiles(account, "") : List.of());
                return out;
            }
            HttpResponse<String> apiResp = send("GET", "/api/status", null);
            boolean healthy = apiResp.statusCode() == 200;
            out.put("healthy", healthy);
            out.put("state", healthy ? "RUNNING" : "UNAVAILABLE");
            if (healthy) {
                JsonNode st = WorkspaceJson.tryParse(apiResp.body());
                out.put("connections", st != null ? st.path("connections").asInt(0) : 0);
                out.put("started", st != null ? st.path("started").asText("") : "");
                out.put("kernels", listKernels(account));
                out.put("files", listFiles(account, ""));
            }
            else {
                out.put("kernels", List.of());
                out.put("files", List.of());
            }
        }
        catch (Exception e) {
            out.put("healthy", false);
            out.put("state", "ERROR");
            out.put("error", e.getMessage());
            out.put("kernels", List.of());
            out.put("files", List.of());
        }
        return out;
    }

    public Map<String, Object> startInstance(String tenant, String account)
    {
        requireEnabled();
        if (config.isHub()) {
            if (account == null || account.isBlank()) {
                throw WorkspaceApiException.badRequest("INVALID_ACCOUNT", "JupyterHub 模式缺少用户账号");
            }
            String userPath = "/hub/api/users/" + encode(account);
            HttpResponse<String> resp = send("POST", userPath + "/server", "{}");
            if (resp.statusCode() == 404) {
                // First-time enterprise OAuth2 user: provision the matching account record in JupyterHub, then spawn.
                HttpResponse<String> created = send("POST", userPath, "{}");
                if (created.statusCode() >= 400 && created.statusCode() != 409) {
                    throw new WorkspaceApiException(502, "JUPYTER_USER_PROVISION_FAILED",
                            "在 JupyterHub 自动登记用户账号失败（HTTP " + created.statusCode() + "），请确认服务 Token 具备 admin:users 权限");
                }
                resp = send("POST", userPath + "/server", "{}");
            }
            if (resp.statusCode() == 400) {
                // JupyterHub returns 400 when the user's server is already running or pending spawn.
                Map<String, Object> current = status(tenant, account);
                String st = String.valueOf(current.get("state"));
                if ("RUNNING".equals(st) || "STARTING".equals(st)) {
                    return current;
                }
            }
            if (resp.statusCode() >= 400) {
                throw new WorkspaceApiException(502, "JUPYTER_START_FAILED", "拉起 JupyterHub 实例失败（HTTP " + resp.statusCode() + "）");
            }
            return status(tenant, account);
        }
        // In JupyterLab instance mode, ensure this account has its own isolated Python 3 / PySpark kernel
        ensureKernelId(account);
        return status(tenant, account);
    }

    public Map<String, Object> stopInstance(String tenant, String account, String kernelId)
    {
        requireEnabled();
        if (config.isHub()) {
            if (account == null || account.isBlank()) {
                throw WorkspaceApiException.badRequest("INVALID_ACCOUNT", "JupyterHub 模式缺少用户账号");
            }
            if (kernelId != null && !kernelId.isBlank()) {
                HttpResponse<String> resp = send("DELETE", apiPrefix(account) + "/api/kernels/" + encode(kernelId.trim()), null);
                if (resp.statusCode() >= 400 && resp.statusCode() != 404) {
                    throw new WorkspaceApiException(502, "JUPYTER_STOP_FAILED", "停止 Jupyter Kernel 失败（HTTP " + resp.statusCode() + "）");
                }
            }
            else {
                HttpResponse<String> resp = send("DELETE", "/hub/api/users/" + encode(account) + "/server", null);
                if (resp.statusCode() >= 400 && resp.statusCode() != 400 && resp.statusCode() != 404) {
                    throw new WorkspaceApiException(502, "JUPYTER_STOP_FAILED", "停止 JupyterHub 实例失败（HTTP " + resp.statusCode() + "）");
                }
            }
            return status(tenant, account);
        }
        if (kernelId == null || kernelId.isBlank()) {
            throw WorkspaceApiException.badRequest("KERNEL_ID_REQUIRED", "共享 JupyterLab 模式下必须指定要停止的 kernelId，避免误停其他成员会话");
        }
        String trimmedKernel = kernelId.trim();
        send("DELETE", "/api/kernels/" + encode(trimmedKernel), null);
        labKernelByAccount.values().removeIf(trimmedKernel::equals);
        return status(tenant, account);
    }

    public List<Map<String, Object>> listFiles(String path)
    {
        return listFiles("", path);
    }

    public List<Map<String, Object>> listFiles(String account, String path)
    {
        if (!isEnabled()) {
            return List.of();
        }
        if (config.isHub() && (account == null || account.isBlank())) {
            return List.of();
        }
        String cleanPath = sanitizeRelativePath(path);
        String p = cleanPath.isEmpty() ? "" : "/" + cleanPath;
        HttpResponse<String> resp = send("GET", apiPrefix(account) + "/api/contents" + p, null);
        if (resp.statusCode() != 200) {
            return List.of();
        }
        JsonNode root = WorkspaceJson.tryParse(resp.body());
        List<Map<String, Object>> out = new ArrayList<>();
        if (root != null && root.has("content") && root.get("content").isArray()) {
            for (JsonNode item : root.get("content")) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", item.path("name").asText(""));
                m.put("path", item.path("path").asText(""));
                m.put("type", item.path("type").asText("file"));
                m.put("lastModified", item.path("last_modified").asText(""));
                out.add(m);
            }
        }
        return out;
    }

    /**
     * Executes Python / PySpark code on a real Jupyter Kernel via Jupyter Server's WebSocket Channels API.
     */
    public Map<String, Object> executeCode(String tenant, String account, String kernelId, String code, long timeoutMs)
    {
        requireEnabled();
        if (code == null || code.isBlank()) {
            throw WorkspaceApiException.badRequest("EMPTY_CODE", "执行代码不能为空");
        }
        if (config.isHub()) {
            Map<String, Object> hubStatus = status(tenant, account);
            String state = String.valueOf(hubStatus.get("state"));
            if ("STARTING".equals(state)) {
                throw new WorkspaceApiException(409, "JUPYTER_SERVER_STARTING", "你的 JupyterHub 个人容器正在启动中，请稍候刷新状态就绪后再运行代码");
            }
            if (!"RUNNING".equals(state)) {
                throw new WorkspaceApiException(409, "JUPYTER_SERVER_NOT_RUNNING", "你的 JupyterHub 个人实例尚未启动，请先点击「启动我的实例」待容器就绪后再运行代码");
            }
        }
        String activeKernel = (kernelId != null && !kernelId.isBlank()) ? kernelId.trim() : ensureKernelId(account);
        long t0 = System.currentTimeMillis();
        String msgId = UUID.randomUUID().toString();
        String sessionId = UUID.randomUUID().toString();

        Object stateLock = new Object();
        StringBuilder stdout = new StringBuilder();
        StringBuilder stderr = new StringBuilder();
        List<String> results = new ArrayList<>();
        String[] errorBox = new String[1];
        CompletableFuture<Void> done = new CompletableFuture<>();
        long boundedTimeoutMs = Math.clamp(timeoutMs, MIN_EXEC_TIMEOUT_MS, MAX_EXEC_TIMEOUT_MS);

        URI wsUri = buildKernelWsUri(account, activeKernel);
        WebSocket.Builder wsBuilder = http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10));
        if (config.token() != null && !config.token().isBlank()) {
            wsBuilder.header("Authorization", "token " + config.token());
        }

        StringBuilder frameBuf = new StringBuilder();
        boolean[] frameOverflow = new boolean[1];
        WebSocket ws;
        try {
            ws = wsBuilder.buildAsync(wsUri, new WebSocket.Listener()
            {
                @Override
                public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last)
                {
                    synchronized (stateLock) {
                        if (!frameOverflow[0]) {
                            int remaining = MAX_OUTPUT_CHARS - frameBuf.length();
                            if (remaining <= 0) {
                                frameOverflow[0] = true;
                                frameBuf.setLength(0);
                            }
                            else if (data.length() > remaining) {
                                frameOverflow[0] = true;
                                frameBuf.setLength(0);
                            }
                            else {
                                frameBuf.append(data);
                            }
                        }
                        if (last) {
                            if (frameOverflow[0]) {
                                frameOverflow[0] = false;
                                frameBuf.setLength(0);
                                appendBounded(stderr, "\n[UQP] 跳过超过 1 MiB 的单帧 Kernel 消息\n");
                            }
                            else {
                                String raw = frameBuf.toString();
                                frameBuf.setLength(0);
                                handleKernelMessage(raw, msgId, stdout, stderr, results, errorBox, done);
                            }
                        }
                    }
                    webSocket.request(1);
                    return null;
                }

                @Override
                public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason)
                {
                    synchronized (stateLock) {
                        if (!done.isDone() && errorBox[0] == null) {
                            errorBox[0] = "Kernel WebSocket 连接已关闭（code=" + statusCode + "）";
                        }
                    }
                    done.complete(null);
                    return null;
                }

                @Override
                public void onError(WebSocket webSocket, Throwable error)
                {
                    done.completeExceptionally(error);
                }
            }).get(10, TimeUnit.SECONDS);
        }
        catch (Exception e) {
            throw new WorkspaceApiException(502, "JUPYTER_WS_FAILED", "连接 Jupyter Kernel WebSocket 失败：" + e.getMessage());
        }

        try {
            Map<String, Object> header = new LinkedHashMap<>();
            header.put("msg_id", msgId);
            header.put("username", account);
            header.put("session", sessionId);
            header.put("date", Instant.now().toString());
            header.put("msg_type", "execute_request");
            header.put("version", "5.3");

            Map<String, Object> content = new LinkedHashMap<>();
            content.put("code", code);
            content.put("silent", false);
            content.put("store_history", true);
            content.put("user_expressions", Map.of());
            content.put("allow_stdin", false);
            content.put("stop_on_error", true);

            Map<String, Object> msg = new LinkedHashMap<>();
            msg.put("header", header);
            msg.put("parent_header", Map.of());
            msg.put("metadata", Map.of("uqp_tenant", tenant, "uqp_account", account));
            msg.put("content", content);
            msg.put("channel", "shell");

            ws.sendText(WorkspaceJson.write(msg), true).join();
            done.get(boundedTimeoutMs, TimeUnit.MILLISECONDS);
        }
        catch (Exception e) {
            synchronized (stateLock) {
                if (errorBox[0] == null) {
                    errorBox[0] = "Kernel 执行超时或异常：" + e.getMessage();
                }
            }
        }
        finally {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");
            }
            catch (Exception ignored) {
            }
        }

        long durationMs = Math.max(1L, System.currentTimeMillis() - t0);
        Map<String, Object> out = new LinkedHashMap<>();
        synchronized (stateLock) {
            out.put("kernelId", activeKernel);
            out.put("status", errorBox[0] == null ? "SUCCEEDED" : "FAILED");
            out.put("stdout", stdout.toString());
            out.put("stderr", stderr.toString());
            out.put("results", List.copyOf(results));
            out.put("error", errorBox[0]);
            out.put("durationMs", durationMs);
        }
        return out;
    }

    private static void appendBounded(StringBuilder target, String text)
    {
        if (text == null || text.isEmpty() || target.length() >= MAX_OUTPUT_CHARS) {
            return;
        }
        int remaining = MAX_OUTPUT_CHARS - target.length();
        if (text.length() <= remaining) {
            target.append(text);
        }
        else {
            target.append(text, 0, remaining);
        }
    }

    private static void handleKernelMessage(
            String raw,
            String expectedMsgId,
            StringBuilder stdout,
            StringBuilder stderr,
            List<String> results,
            String[] errorBox,
            CompletableFuture<Void> done)
    {
        JsonNode root = WorkspaceJson.tryParse(raw);
        if (root == null) return;
        String parentId = root.path("parent_header").path("msg_id").asText("");
        if (!expectedMsgId.equals(parentId)) return;
        String msgType = root.path("msg_type").asText("");
        JsonNode content = root.path("content");
        switch (msgType) {
            case "stream" -> {
                String text = content.path("text").asText("");
                if ("stderr".equals(content.path("name").asText(""))) appendBounded(stderr, text);
                else appendBounded(stdout, text);
            }
            case "execute_result", "display_data" -> {
                String plain = content.path("data").path("text/plain").asText("");
                if (!plain.isBlank() && results.size() < 200) {
                    results.add(plain.length() > MAX_OUTPUT_CHARS ? plain.substring(0, MAX_OUTPUT_CHARS) : plain);
                }
            }
            case "error" -> {
                String ename = content.path("ename").asText("Error");
                String evalue = content.path("evalue").asText("");
                errorBox[0] = ename + ": " + evalue;
            }
            case "status" -> {
                if ("idle".equals(content.path("execution_state").asText(""))) {
                    done.complete(null);
                }
            }
            case "execute_reply" -> {
                if (!"ok".equals(content.path("status").asText("ok")) && errorBox[0] == null) {
                    errorBox[0] = content.path("ename").asText("Error") + ": " + content.path("evalue").asText("");
                }
            }
            default -> {
            }
        }
    }

    private List<Map<String, Object>> listKernels(String account)
    {
        HttpResponse<String> resp = send("GET", apiPrefix(account) + "/api/kernels", null);
        if (resp.statusCode() != 200) return List.of();
        JsonNode arr = WorkspaceJson.tryParse(resp.body());
        List<Map<String, Object>> out = new ArrayList<>();
        if (arr != null && arr.isArray()) {
            for (JsonNode k : arr) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", k.path("id").asText(""));
                m.put("name", k.path("name").asText("python3"));
                m.put("executionState", k.path("execution_state").asText("idle"));
                m.put("lastActivity", k.path("last_activity").asText(""));
                out.add(m);
            }
        }
        return out;
    }

    private String ensureKernelId(String account)
    {
        List<Map<String, Object>> existing = listKernels(account);
        if (config.isHub()) {
            if (!existing.isEmpty()) {
                return String.valueOf(existing.getFirst().get("id"));
            }
            return createKernel(account, "python3");
        }
        String key = (account == null || account.isBlank()) ? "_anonymous" : account.trim();
        String assigned = labKernelByAccount.get(key);
        if (assigned != null && existing.stream().anyMatch(k -> assigned.equals(String.valueOf(k.get("id"))))) {
            return assigned;
        }
        String created = createKernel(account, "python3");
        labKernelByAccount.put(key, created);
        return created;
    }

    private String createKernel(String account, String name)
    {
        HttpResponse<String> resp = send("POST", apiPrefix(account) + "/api/kernels", WorkspaceJson.write(Map.of("name", name)));
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new WorkspaceApiException(502, "JUPYTER_KERNEL_CREATE_FAILED", "创建 Jupyter Kernel 失败（HTTP " + resp.statusCode() + "）");
        }
        JsonNode node = WorkspaceJson.tryParse(resp.body());
        String id = node != null ? node.path("id").asText("") : "";
        if (id.isBlank()) {
            throw new WorkspaceApiException(502, "JUPYTER_KERNEL_CREATE_FAILED", "Jupyter 返回的 Kernel ID 为空");
        }
        return id;
    }

    private String launchUrl(String account)
    {
        if (config.publicUrl() == null || config.publicUrl().isBlank()) return "";
        if (config.isHub()) {
            return config.publicUrl() + "/user/" + encode(account) + "/lab";
        }
        // Never leak shared admin/API tokens in browser URLs (Referer/history/multi-tenant exposure).
        return config.publicUrl() + "/lab";
    }

    private URI buildKernelWsUri(String account, String kernelId)
    {
        String base = config.url();
        String wsBase = base.startsWith("https://") ? "wss://" + base.substring("https://".length())
                : (base.startsWith("http://") ? "ws://" + base.substring("http://".length()) : base);
        String suffix = apiPrefix(account) + "/api/kernels/" + encode(kernelId) + "/channels";
        return URI.create(wsBase + suffix);
    }

    private String apiPrefix(String account)
    {
        if (config.isHub()) {
            if (account == null || account.isBlank()) {
                throw WorkspaceApiException.badRequest("INVALID_ACCOUNT", "JupyterHub 模式缺少用户账号");
            }
            return "/user/" + encode(account);
        }
        return "";
    }

    private static String sanitizeRelativePath(String raw)
    {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        if (raw.indexOf(0) >= 0 || raw.contains("\\")) {
            throw WorkspaceApiException.badRequest("INVALID_PATH", "Jupyter 目录路径包含非法字符");
        }
        String trimmed = raw.replaceAll("^/+", "").replaceAll("/+$", "");
        if (trimmed.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (String seg : trimmed.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                throw WorkspaceApiException.badRequest("INVALID_PATH", "禁止越权目录遍历路径");
            }
            if (!out.isEmpty()) {
                out.append('/');
            }
            out.append(encode(seg));
        }
        return out.toString();
    }

    private void requireEnabled()
    {
        if (!isEnabled()) {
            throw new WorkspaceApiException(503, "JUPYTER_NOT_CONFIGURED", "未配置真实 Jupyter 实例服务");
        }
    }

    private HttpResponse<String> send(String method, String path, String jsonBody)
    {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(config.url() + path)).timeout(TIMEOUT);
        if (config.token() != null && !config.token().isBlank()) {
            b.header("Authorization", "token " + config.token());
        }
        if (jsonBody != null) {
            b.header("Content-Type", "application/json");
            b.method(method, HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        }
        else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        try {
            return http.send(b.build(), HttpResponse.BodyHandlers.limiting(
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), 4L * 1024 * 1024));
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new WorkspaceApiException(502, "JUPYTER_INTERRUPTED", "请求 Jupyter 服务被中断");
        }
        catch (IOException e) {
            throw new WorkspaceApiException(502, "JUPYTER_UNREACHABLE", "无法连接真实 Jupyter 服务：" + e.getMessage());
        }
    }

    private static String resolveHubServerState(JsonNode userNode)
    {
        if (userNode == null) {
            return "STOPPED";
        }
        JsonNode defaultServer = userNode.path("servers").path("");
        String pending = defaultServer.path("pending").asText("");
        if (pending.isEmpty()) {
            pending = userNode.path("pending").asText("");
        }
        if ("spawn".equalsIgnoreCase(pending)) {
            return "STARTING";
        }
        if ("stop".equalsIgnoreCase(pending)) {
            return "STOPPING";
        }
        if (defaultServer.path("ready").asBoolean(false)) {
            return "RUNNING";
        }
        if (!userNode.path("server").asText("").isEmpty() && pending.isEmpty()) {
            return "RUNNING";
        }
        return "STOPPED";
    }

    private static String encode(String s)
    {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
