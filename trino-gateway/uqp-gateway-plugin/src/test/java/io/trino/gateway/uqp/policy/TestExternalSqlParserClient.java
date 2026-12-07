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
package io.trino.gateway.uqp.policy;

import com.sun.net.httpserver.HttpServer;
import io.trino.gateway.uqp.config.UqpConfig;
import io.trino.gateway.uqp.policy.ExternalSqlParserClient.ExternalParseResult;
import io.trino.gateway.uqp.policy.ExternalSqlParserClient.ParsedTable;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestExternalSqlParserClient
{
    @Test
    void readsTheParserContract()
            throws Exception
    {
        ExternalParseResult ok = ExternalSqlParserClient.parseResponse("""
                {"ok": true, "statementType": "insert", "readOnly": false,
                 "tables": [{"schema": "s", "table": "t", "access": "WRITE"}, {"schema": "s", "table": "src", "access": "READ"}]}
                """);
        assertThat(ok.statementType()).isEqualTo("INSERT");
        assertThat(ok.readOnly()).isFalse();
        assertThat(ok.tables()).containsExactly(new ParsedTable("s", "t", true), new ParsedTable("s", "src", false));

        ExternalParseResult refused = ExternalSqlParserClient.parseResponse("{\"ok\": false, \"errorCode\": \"CATALOG_PREFIX\", \"errorMessage\": \"no\"}");
        assertThat(refused.ok()).isFalse();
        assertThat(refused.errorCode()).isEqualTo("CATALOG_PREFIX");
    }

    @Test
    void aMissingFieldIsABrokenContractNotARead()
    {
        // Absent readOnly or access used to default to a read
        for (String body : List.of(
                "{}",
                "{\"ok\": \"yes\"}",
                "{\"ok\": true, \"statementType\": \"SELECT\", \"tables\": []}",
                "{\"ok\": true, \"readOnly\": true, \"tables\": []}",
                "{\"ok\": true, \"statementType\": \"SELECT\", \"readOnly\": true}",
                "{\"ok\": true, \"statementType\": \"SELECT\", \"readOnly\": true, \"tables\": [{\"schema\": \"s\", \"table\": \"t\"}]}",
                "{\"ok\": true, \"statementType\": \"SELECT\", \"readOnly\": true, \"tables\": [{\"schema\": \"s\", \"table\": \"t\", \"access\": \"read\"}]}",
                "{\"ok\": true, \"statementType\": \"SELECT\", \"readOnly\": true, \"tables\": [{\"schema\": \"s\", \"access\": \"READ\"}]}",
                "not json")) {
            assertThatThrownBy(() -> ExternalSqlParserClient.parseResponse(body)).as(body).isInstanceOf(IOException.class);
        }
    }

    @Test
    void precomputedSqlHashCachesSuccessAndNonRetryableErrorButNotRetryableError()
            throws Exception
    {
        AtomicInteger hits = new AtomicInteger();
        AtomicReference<String> nextResponse = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/analyze", exchange -> {
            hits.incrementAndGet();
            byte[] payload = nextResponse.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.start();
        try {
            UqpConfig cfg = UqpConfig.fromProperties(Map.of(
                    "uqp.parser.url", "http://127.0.0.1:" + server.getAddress().getPort() + "///"));
            ExternalSqlParserClient client = new ExternalSqlParserClient(cfg);

            nextResponse.set("{\"ok\": true, \"statementType\": \"SELECT\", \"readOnly\": true, \"tables\": [{\"schema\": \"s\", \"table\": \"t\", \"access\": \"READ\"}]}");
            ExternalParseResult ok1 = client.analyze("mysql", "SELECT * FROM s.t", "s", "hash-ok");
            ExternalParseResult ok2 = client.analyze("mysql", "SELECT * FROM s.t", "s", "hash-ok");
            assertThat(ok1.ok()).isTrue();
            assertThat(ok2).isSameAs(ok1);
            assertThat(hits.get()).isEqualTo(1);

            nextResponse.set("{\"ok\": false, \"errorCode\": \"TIMEOUT\", \"errorMessage\": \"slow\", \"retryable\": true}");
            assertThat(client.analyze("mysql", "SELECT slow", "s", "hash-retry").ok()).isFalse();
            assertThat(client.analyze("mysql", "SELECT slow", "s", "hash-retry").ok()).isFalse();
            assertThat(hits.get()).isEqualTo(3);

            nextResponse.set("{\"ok\": false, \"errorCode\": \"SYNTAX_ERROR\", \"errorMessage\": \"bad\", \"retryable\": false}");
            assertThat(client.analyze("mysql", "SELECT ???", "s", "hash-bad").ok()).isFalse();
            assertThat(client.analyze("mysql", "SELECT ???", "s", "hash-bad").ok()).isFalse();
            assertThat(hits.get()).isEqualTo(4);
        }
        finally {
            server.stop(0);
        }
    }
}
