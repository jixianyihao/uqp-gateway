package io.trino.cli.bd;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLHandshakeException;

import java.net.ConnectException;

import static org.assertj.core.api.Assertions.assertThat;

class TestBdCliMessages
{
    @BeforeEach
    void noRun()
    {
        BdCli.reset();
    }

    @Test
    void invalidResponseBecomesTheGatewaysReason()
    {
        RuntimeException error = new RuntimeException("Error starting query at https://uqp-gateway.uqp.svc.cluster.local:8443/v1/statement returned an invalid"
                + " response: JsonResponse{statusCode=429, headers={retry-after=[5]}, hasValue=false} [Error: {\"code\":\"CONCURRENCY_FULL\",\"message\":\"资源组 rg_a 并发已满（20/20）\"}]");
        assertThat(BdCli.describe(error, false)).isEqualTo("网关拒绝了请求（HTTP 429 CONCURRENCY_FULL）：资源组 rg_a 并发已满（20/20）");
        assertThat(BdCli.errorCode(error)).isEqualTo("CONCURRENCY_FULL");
        // --debug keeps the raw message
        assertThat(BdCli.describe(error, true)).contains("uqp-gateway.uqp.svc.cluster.local:8443");
    }

    @Test
    void retriedUnavailableAndAuthenticationFailures()
    {
        RuntimeException retried = new RuntimeException("Error fetching next (attempts: 12, duration: 2.00m)",
                new RuntimeException("Expected http code 200 but got 503\nResponse body was: {\"code\":\"PARSER_UNAVAILABLE\",\"message\":\"SQL 解析服务暂时不可用\"}"));
        assertThat(BdCli.describe(retried, false)).isEqualTo("网关暂时不可用（HTTP 503 PARSER_UNAVAILABLE）：SQL 解析服务暂时不可用");
        RuntimeException plain = new RuntimeException("Authentication failed: 缺少 token");
        assertThat(BdCli.describe(plain, false)).isEqualTo("认证失败（HTTP 401）：缺少 token");
        assertThat(BdCli.errorCode(plain)).isEqualTo("HTTP_401");
    }

    @Test
    void transportErrorsHideInternalAddressesAndGiveAHint()
    {
        RuntimeException connect = new RuntimeException("java.net.ConnectException: Failed to connect to uqp-gateway.uqp.svc.cluster.local/10.96.4.7:8443",
                new ConnectException("Connection refused"));
        assertThat(BdCli.describe(connect, false))
                .doesNotContain("uqp-gateway.uqp.svc.cluster.local")
                .doesNotContain("10.96.4.7")
                .contains("<内部地址>")
                .contains("提示：连不上网关");
        assertThat(BdCli.errorCode(connect)).isEqualTo("CONNECT_ERROR");

        RuntimeException tls = new RuntimeException("PKIX path building failed", new SSLHandshakeException("unable to find valid certification path"));
        assertThat(BdCli.describe(tls, false)).contains("提示：无法与网关建立可信的 HTTPS 连接");
        assertThat(BdCli.errorCode(tls)).isEqualTo("TLS_ERROR");
    }

    @Test
    void plainTextRejectionsAreShownAsGiven()
    {
        assertThat(BdCli.gatewayRejection(403, "path denied")).isEqualTo("网关拒绝了请求（HTTP 403）：path denied");
        assertThat(BdCli.gatewayRejection(502, "")).isEqualTo("网关暂时不可用（HTTP 502）");
        assertThat(BdCli.redactAddresses("see http://10.0.0.1:8080/ui and trino://gw.uqp.svc:443")).isEqualTo("see http://<内部地址>/ui and trino://<内部地址>");
    }
}
