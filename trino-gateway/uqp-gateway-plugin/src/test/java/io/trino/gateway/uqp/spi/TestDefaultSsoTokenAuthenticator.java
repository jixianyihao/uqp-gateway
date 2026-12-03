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
package io.trino.gateway.uqp.spi;

import com.sun.net.httpserver.HttpServer;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.spi.UqpSpis.PersonTokenValidation;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

class TestDefaultSsoTokenAuthenticator
{
    @Test
    void acceptsOnlyTokensIssuedToThePlatform()
            throws Exception
    {
        AtomicReference<String> reply = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), 0), 0);
        server.createContext("/introspect", exchange -> {
            byte[] body = reply.get().getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/introspect";
            DefaultSsoTokenAuthenticator sso = new DefaultSsoTokenAuthenticator(UqpConfig.fromProperties(Map.of("uqp.auth.sso.introspection-url", url)));

            reply.set("{\"active\":true,\"sub\":\"alice\",\"aud\":\"uqp-gateway\",\"exp\":1796123456}");
            PersonTokenValidation ours = sso.validatePersonToken("token-a");
            assertThat(ours.active()).isTrue();
            assertThat(ours.account()).isEqualTo("alice");

            reply.set("{\"active\":true,\"sub\":\"alice\",\"aud\":[\"bi-portal\",\"uqp-gateway\"]}");
            assertThat(sso.validatePersonToken("token-b").active()).isTrue();

            // A token the SSO issued to another application, or one with no audience, is not ours
            reply.set("{\"active\":true,\"sub\":\"alice\",\"aud\":\"bi-portal\"}");
            assertThat(sso.validatePersonToken("token-c").active()).isFalse();
            reply.set("{\"active\":true,\"sub\":\"alice\"}");
            assertThat(sso.validatePersonToken("token-d").active()).isFalse();
            reply.set("{\"active\":false}");
            assertThat(sso.validatePersonToken("token-e").active()).isFalse();
        }
        finally {
            server.stop(0);
        }
    }
}
