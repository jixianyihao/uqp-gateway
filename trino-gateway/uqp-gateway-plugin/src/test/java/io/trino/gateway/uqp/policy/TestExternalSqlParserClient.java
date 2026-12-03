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

import io.trino.gateway.uqp.policy.ExternalSqlParserClient.ExternalParseResult;
import io.trino.gateway.uqp.policy.ExternalSqlParserClient.ParsedTable;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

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
        // UQP-GW-05: absent readOnly or access used to default to a read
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
}
