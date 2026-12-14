package io.uqp.console.clients;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.console.ServiceTokenService;
import io.uqp.console.http.ApiException;
import io.uqp.console.http.Json;
import io.uqp.console.http.SafeOutboundHttp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Calls the analytic gateway's management endpoints ({@code /uqp/v1/*} and upstream {@code /gateway/backend/*}),
 * each call signed with a fresh short-lived {@code svc_uqp_console} JWT.
 */
public final class GatewayClient
{
    private static final Logger log = LoggerFactory.getLogger(GatewayClient.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_BODY_IN_ERROR = 2000;
    static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;

    /** One answer of the gateway. */
    public record Result(int status, String body)
    {
        public boolean ok()
        {
            return status >= 200 && status < 300;
        }

        public JsonNode json()
        {
            return Json.tryParse(body);
        }
    }

    private final String baseUrl;
    private final HttpClient http;
    private final ServiceTokenService tokens;

    public GatewayClient(String baseUrl, HttpClient http, ServiceTokenService tokens)
    {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.http = http;
        this.tokens = tokens;
    }

    public Result get(String pathAndQuery)
            throws IOException
    {
        return send(request(pathAndQuery).GET());
    }

    public Result postJson(String path, String json)
            throws IOException
    {
        return send(request(path)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json == null || json.isBlank() ? "{}" : json, StandardCharsets.UTF_8)));
    }

    public Result postText(String path, String text)
            throws IOException
    {
        return send(request(path)
                .header("Content-Type", "text/plain; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(text == null ? "" : text, StandardCharsets.UTF_8)));
    }

    private HttpRequest.Builder request(String pathAndQuery)
    {
        return HttpRequest.newBuilder(URI.create(baseUrl + pathAndQuery))
                .timeout(TIMEOUT)
                .header("Authorization", "Bearer " + tokens.signConsoleAdminToken());
    }

    private Result send(HttpRequest.Builder builder)
            throws IOException
    {
        HttpRequest request = builder.build();
        try {
            SafeOutboundHttp.validateOutboundUri(request.uri());
        }
        catch (IllegalArgumentException e) {
            throw new IOException("blocked outbound gateway target: " + e.getMessage(), e);
        }
        try {
            HttpResponse<String> response = http.send(request, SafeOutboundHttp.boundedString(MAX_RESPONSE_BYTES));
            return new Result(response.statusCode(), response.body());
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while calling the gateway", e);
        }
    }

    /** URL-encodes a query value or a path segment. */
    public static String encode(String value)
    {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** The 502 answer when the gateway answered with an error: what happened in plain words, plus its status and body. */
    public static ApiException failed(String what, Result result)
    {
        log.warn("Gateway call failed: {} -> HTTP {} {}", what, result.status(), abbreviate(result.body()));
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("gatewayStatus", result.status());
        details.put("gatewayBody", Json.parseOrText(abbreviate(result.body())));
        return new ApiException(502, "GATEWAY_ERROR", what + "没有成功：" + explain(result), null, details);
    }

    /** The 502 answer when the gateway could not be reached (there is no gateway status to report). */
    public static ApiException unreachable(String what, IOException e)
    {
        log.warn("Gateway call failed: {} -> {}", what, e.toString());
        return new ApiException(502, "GATEWAY_ERROR",
                what + "没有成功：连不上分析网关（" + e.getClass().getSimpleName() + "），请稍后重试；一直这样请检查分析网关是否在运行");
    }

    /**
     * Why the gateway refused, in plain words, for the codes its management endpoints return
     * (UqpPlatformResource / UqpAuthService); anything else is described by its HTTP status.
     */
    public static String explain(Result result)
    {
        JsonNode json = result.json();
        String code = json != null && json.hasNonNull("code") ? json.get("code").asText() : "";
        return switch (code) {
            // Current gateways do not check the console's own calls against the network list; an older one does.
            case "SOURCE_NOT_ALLOWED" -> "网关拒绝了控制台的来源地址。新版分析网关不按「入口允许网段」检查控制台，请确认分析网关已更新；"
                    + "临时办法是在「入口允许网段」的分析入口里加上控制台所在的集群网段";
            case "ADMIN_ONLY" -> "网关只接受控制台自己的服务账号 svc_uqp_console 调用这个接口";
            case "REVOKED" -> "网关不再认控制台的签名：服务账号 svc_uqp_console 被停用了。请到「服务账号」把它启用";
            case "TOKEN_EXPIRED" -> "网关认为控制台的签名已过期，请检查控制台所在机器的时间是否准确";
            case "BAD_TOKEN", "MISSING_TOKEN" -> "网关不认控制台的签名，请检查控制台的签名密钥和网关上的控制台公钥是否是一对";
            case "USAGE_UNAVAILABLE" -> "网关暂时算不出用量（连不上 Redis），请稍后再试";
            default -> "网关返回 HTTP " + result.status() + (code.isEmpty() ? "" : "（" + code + "）")
                    + "，请稍后重试；一直这样请检查分析网关是否正常";
        };
    }

    private static String abbreviate(String body)
    {
        if (body == null) {
            return "";
        }
        return body.length() <= MAX_BODY_IN_ERROR ? body : body.substring(0, MAX_BODY_IN_ERROR) + "...";
    }

    /** An HTTP client that trusts BOTH the platform CA bundle (when present) and the JVM default CAs. */
    public static HttpClient httpClient(Path caCertFile)
    {
        HttpClient.Builder builder = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER);
        if (caCertFile != null && Files.isRegularFile(caCertFile)) {
            try (InputStream in = Files.newInputStream(caCertFile)) {
                java.util.Collection<? extends Certificate> certs = CertificateFactory.getInstance("X.509").generateCertificates(in);
                if (certs.isEmpty()) {
                    throw new IllegalStateException("CA bundle contains no X.509 certificates");
                }
                TrustManagerFactory defaultTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                defaultTmf.init((KeyStore) null);
                javax.net.ssl.X509TrustManager jvmTm = findX509(defaultTmf.getTrustManagers());

                KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
                trust.load(null, null);
                int idx = 0;
                for (Certificate ca : certs) {
                    trust.setCertificateEntry("uqp-ca-" + idx++, ca);
                }
                TrustManagerFactory customTmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                customTmf.init(trust);
                javax.net.ssl.X509TrustManager customTm = findX509(customTmf.getTrustManagers());

                javax.net.ssl.X509TrustManager combined = new javax.net.ssl.X509TrustManager()
                {
                    @Override
                    public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String authType)
                            throws java.security.cert.CertificateException
                    {
                        try {
                            customTm.checkClientTrusted(chain, authType);
                        }
                        catch (java.security.cert.CertificateException e) {
                            try {
                                jvmTm.checkClientTrusted(chain, authType);
                            }
                            catch (java.security.cert.CertificateException jvmEx) {
                                jvmEx.addSuppressed(e);
                                throw jvmEx;
                            }
                        }
                    }

                    @Override
                    public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String authType)
                            throws java.security.cert.CertificateException
                    {
                        try {
                            customTm.checkServerTrusted(chain, authType);
                        }
                        catch (java.security.cert.CertificateException e) {
                            try {
                                jvmTm.checkServerTrusted(chain, authType);
                            }
                            catch (java.security.cert.CertificateException jvmEx) {
                                jvmEx.addSuppressed(e);
                                throw jvmEx;
                            }
                        }
                    }

                    @Override
                    public java.security.cert.X509Certificate[] getAcceptedIssuers()
                    {
                        java.util.List<java.security.cert.X509Certificate> all = new java.util.ArrayList<>();
                        all.addAll(java.util.Arrays.asList(customTm.getAcceptedIssuers()));
                        all.addAll(java.util.Arrays.asList(jvmTm.getAcceptedIssuers()));
                        return all.toArray(java.security.cert.X509Certificate[]::new);
                    }
                };
                SSLContext ssl = SSLContext.getInstance("TLS");
                ssl.init(null, new javax.net.ssl.TrustManager[] {combined}, null);
                builder.sslContext(ssl);
            }
            catch (Exception e) {
                log.warn("Could not load the CA bundle {}; using the JVM trust store", caCertFile, e);
            }
        }
        return builder.build();
    }

    private static javax.net.ssl.X509TrustManager findX509(javax.net.ssl.TrustManager[] managers)
    {
        for (javax.net.ssl.TrustManager tm : managers) {
            if (tm instanceof javax.net.ssl.X509TrustManager x) {
                return x;
            }
        }
        throw new IllegalStateException("No X509TrustManager available");
    }
}
