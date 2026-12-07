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
package io.trino.gateway.uqp.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.trino.gateway.uqp.config.ServingSnapshotParser.InvalidSnapshotException;
import io.trino.gateway.uqp.config.ServingSnapshotParser.Parsed;
import io.trino.gateway.uqp.config.UqpModels.AdapterGroupMeta;
import io.trino.gateway.uqp.config.UqpModels.EngineType;
import io.trino.gateway.uqp.config.UqpModels.SelectionStrategy;
import io.trino.gateway.uqp.config.UqpModels.ServingAccount;
import io.trino.gateway.uqp.config.UqpModels.ServingDataSource;
import io.trino.gateway.uqp.config.UqpModels.ServingGuardRule;
import io.trino.gateway.uqp.config.UqpModels.ServingSnapshot;
import io.trino.gateway.uqp.config.UqpModels.TenantGatewayMeta;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TestServingSnapshotParser
{
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * What the console's ServingSnapshot.content builds (and the seed ConfigMap of 02-gateway-serving.yaml holds).
     */
    static final String CONSOLE_SNAPSHOT = """
            {
              "version": "live-0123456789abcdef",
              "allowedNetworks": ["10.0.0.0/8", "0.0.0.0/0"],
              "serviceAccounts": {"svc_web_portal": {"status": "ACTIVE", "workload": "SERVING"}},
              "revokedJtis": ["j-old", "j-revoked"],
              "adapterGroups": {
                "db-serving-g1": {"name": "db-serving-g1", "groupSlug": "dbsg1", "kind": "DB", "entry": "serving", "sparkPool": null,
                                  "statefulSet": "uqp-db-adapter-serving", "headlessService": "uqp-db-adapter-serving.uqp.svc.cluster.local",
                                  "port": 8080, "strategy": "ROUND_ROBIN"}
              },
              "trinoBackends": {"trino-local-1": "http://uqp-trino.uqp.svc.cluster.local:8080/"},
              "datasources": {
                "10": {"engine": "TRINO", "adapterGroup": null, "trinoCluster": "trino-local-1"},
                "48": {"engine": "MYSQL", "adapterGroup": "db-serving-g1", "trinoCluster": null}
              },
              "servingGrants": {"svc_web_portal": ["10", "48"]},
              "guardRules": {
                "48": {"maxRunTimeSec": 15, "maxRows": 10000, "maxBytes": 20971520, "maxConcurrencyPerInstance": 16},
                "*": {"maxRunTimeSec": 5, "maxRows": null, "maxBytes": null, "maxConcurrencyPerInstance": 4}
              }
            }
            """;

    @Test
    void readsTheConsolesSnapshot()
            throws Exception
    {
        Parsed parsed = ServingSnapshotParser.parse(CONSOLE_SNAPSHOT);
        assertThat(parsed.problems()).isEmpty();
        ServingSnapshot snap = parsed.snapshot();
        assertThat(snap.version()).isEqualTo("live-0123456789abcdef");
        assertThat(snap.allowedNetworks()).containsExactly("10.0.0.0/8", "0.0.0.0/0");
        assertThat(snap.serviceAccounts()).containsExactly(Map.entry("svc_web_portal", new ServingAccount("ACTIVE", "SERVING")));
        assertThat(snap.revokedJtis()).containsExactlyInAnyOrder("j-old", "j-revoked");
        assertThat(snap.adapterGroups()).containsExactly(Map.entry("db-serving-g1", new AdapterGroupMeta("db-serving-g1", "dbsg1", "DB", "serving", null,
                "uqp-db-adapter-serving", "uqp-db-adapter-serving.uqp.svc.cluster.local", 8080, SelectionStrategy.ROUND_ROBIN)));
        // The trailing slash is dropped, so paths can be appended
        assertThat(snap.trinoBackends()).containsExactly(Map.entry("trino-local-1", "http://uqp-trino.uqp.svc.cluster.local:8080"));
        assertThat(snap.datasources()).containsOnly(
                Map.entry("10", new ServingDataSource(EngineType.TRINO, null, "trino-local-1")),
                Map.entry("48", new ServingDataSource(EngineType.MYSQL, "db-serving-g1", null)));
        assertThat(snap.servingGrants()).containsExactly(Map.entry("svc_web_portal", Set.of("10", "48")));
        // A null cap means "not set": the adapter then applies its own default
        assertThat(snap.guardRules()).containsOnly(
                Map.entry("48", new ServingGuardRule(15, 10_000L, 20_971_520L, 16)),
                Map.entry("*", new ServingGuardRule(5, null, null, 4)));
        // Backward compatibility: snapshots without tenant / dedicatedGateways default cleanly
        assertThat(snap.serviceAccounts().get("svc_web_portal").tenant()).isEqualTo("public");
        assertThat(snap.dedicatedGateways()).isEmpty();
    }

    @Test
    void parsesAccountTenantsAndDedicatedGateways()
            throws Exception
    {
        ObjectNode root = (ObjectNode) MAPPER.readTree(CONSOLE_SNAPSHOT);
        ObjectNode accounts = root.withObjectProperty("serviceAccounts");
        accounts.putObject("svc_bi_web").put("status", "ACTIVE").put("workload", "SERVING").put("tenant", "bi");
        accounts.putObject("svc_blank_tenant").put("status", "ACTIVE").put("workload", "SERVING").put("tenant", "  ");
        ObjectNode dedicated = root.putObject("dedicatedGateways");
        dedicated.putObject("bi").put("gatewayName", "uqp-gw-serving-bi").put("endpointUrl", "https://serving-bi.uqp.local:8443");
        dedicated.putObject("risk").put("endpointUrl", "https://serving-risk.uqp.local:8443");
        dedicated.putObject("bad_empty").put("gatewayName", "gw-bad").put("endpointUrl", " ");
        dedicated.put("bad_shape", "not-an-object");

        Parsed parsed = ServingSnapshotParser.parse(root.toString());
        ServingSnapshot snap = parsed.snapshot();
        assertThat(snap.serviceAccounts().get("svc_web_portal")).isEqualTo(new ServingAccount("ACTIVE", "SERVING", "public"));
        assertThat(snap.serviceAccounts().get("svc_bi_web")).isEqualTo(new ServingAccount("ACTIVE", "SERVING", "bi"));
        assertThat(snap.serviceAccounts().get("svc_blank_tenant")).isEqualTo(new ServingAccount("ACTIVE", "SERVING", "public"));
        assertThat(snap.dedicatedGateways()).containsOnly(
                Map.entry("bi", new TenantGatewayMeta("bi", "serving", "uqp-gw-serving-bi", "https://serving-bi.uqp.local:8443")),
                Map.entry("risk", new TenantGatewayMeta("risk", "serving", "", "https://serving-risk.uqp.local:8443")));
        assertThat(parsed.problems()).hasSize(2)
                .anyMatch(p -> p.startsWith("dedicatedGateways.bad_empty"))
                .anyMatch(p -> p.startsWith("dedicatedGateways.bad_shape"));

        // Explicit null dedicatedGateways is treated as absent (rolling-upgrade safe)
        Parsed nullDedicated = ServingSnapshotParser.parse(with("dedicatedGateways", null));
        assertThat(nullDedicated.problems()).isEmpty();
        assertThat(nullDedicated.snapshot().dedicatedGateways()).isEmpty();

        // Non-object dedicatedGateways is rejected cleanly
        assertInvalid(with("dedicatedGateways", List.of("bad")), "dedicatedGateways has the wrong type");
    }

    @Test
    void refusesWhatIsNotACompleteSnapshot()
    {
        // These used to be swapped in, after which every website request failed with an NPE
        assertInvalid(null, "not a JSON object");
        assertInvalid("null", "not a JSON object");
        assertInvalid("[]", "not a JSON object");
        assertInvalid("{not json", "not valid JSON");
        for (String part : ServingSnapshotParser.REQUIRED_PARTS) {
            assertInvalid(without(part), "missing " + part);
            assertInvalid(with(part, null), "missing " + part);
        }
        assertInvalid(with("version", "  "), "blank version");
        assertInvalid(with("version", 7), "version has the wrong type");
        assertInvalid(with("revokedJtis", Map.of()), "revokedJtis has the wrong type");
        assertInvalid(with("datasources", List.of()), "datasources has the wrong type");
    }

    @Test
    void anEmptySnapshotIsValidAndAdmitsNobody()
            throws Exception
    {
        Parsed parsed = ServingSnapshotParser.parse("""
                {"version": "v0", "allowedNetworks": [], "serviceAccounts": {}, "revokedJtis": [], "adapterGroups": {},
                 "trinoBackends": {}, "datasources": {}, "servingGrants": {}, "guardRules": {}}
                """);
        assertThat(parsed.problems()).isEmpty();
        assertThat(parsed.snapshot().allowedNetworks()).isEmpty();
        assertThat(parsed.snapshot().serviceAccounts()).isEmpty();
    }

    @Test
    void aBadEntryIsLeftOutAndTheRestStillApplies()
            throws Exception
    {
        ObjectNode root = (ObjectNode) MAPPER.readTree(CONSOLE_SNAPSHOT);
        root.withArrayProperty("allowedNetworks").add("10.0.0.0/33");
        ObjectNode groups = root.withObjectProperty("adapterGroups");
        groups.putObject("bad-slug").put("groupSlug", "DB_1").put("statefulSet", "s").put("headlessService", "h");
        groups.putObject("bad-port").put("groupSlug", "dbx").put("statefulSet", "s").put("headlessService", "h").put("port", 70000);
        groups.putObject("bad-strategy").put("groupSlug", "dby").put("statefulSet", "s").put("headlessService", "h").put("strategy", "FASTEST");
        groups.putObject("same-slug").put("groupSlug", "dbsg1").put("statefulSet", "s").put("headlessService", "h").put("kind", "DB").put("entry", "serving");
        root.withObjectProperty("trinoBackends").put("trino-bad", "ftp://somewhere");
        ObjectNode datasources = root.withObjectProperty("datasources");
        datasources.putObject("11").put("engine", "TRINO").put("trinoCluster", "trino-missing");
        datasources.putObject("12").put("engine", "TRINO").put("adapterGroup", "db-serving-g1");
        datasources.putObject("49").put("engine", "MYSQL").put("adapterGroup", "db-analytic-g1");
        datasources.putObject("50").put("engine", "ORACLE").put("adapterGroup", "db-serving-g1");
        ObjectNode rules = root.withObjectProperty("guardRules");
        rules.putObject("49").put("maxRows", 10);
        rules.putObject("51").put("maxRunTimeSec", 0);
        rules.putObject("52").put("maxRunTimeSec", 30).put("maxRows", 0).put("maxBytes", -1).put("maxConcurrencyPerInstance", 0);

        Parsed parsed = ServingSnapshotParser.parse(root.toString());
        ServingSnapshot snap = parsed.snapshot();
        // Revocations, accounts and the good entries all apply
        assertThat(snap.revokedJtis()).contains("j-revoked");
        assertThat(snap.serviceAccounts()).containsKey("svc_web_portal");
        assertThat(snap.allowedNetworks()).containsExactly("10.0.0.0/8", "0.0.0.0/0");
        assertThat(snap.adapterGroups()).containsOnlyKeys("db-serving-g1");
        assertThat(snap.trinoBackends()).containsOnlyKeys("trino-local-1");
        assertThat(snap.datasources()).containsOnlyKeys("10", "48");
        assertThat(snap.guardRules()).containsOnlyKeys("48", "*", "52");
        // Caps that are zero or negative are not sent rather than read as "no cap"
        assertThat(snap.guardRules().get("52")).isEqualTo(new ServingGuardRule(30, null, null, null));
        assertThat(parsed.problems()).hasSize(12)
                .anyMatch(p -> p.startsWith("allowedNetworks"))
                .anyMatch(p -> p.startsWith("adapterGroups.bad-slug"))
                .anyMatch(p -> p.startsWith("adapterGroups.bad-port"))
                .anyMatch(p -> p.startsWith("adapterGroups.bad-strategy"))
                .anyMatch(p -> p.equals("adapterGroups.same-slug uses groupSlug dbsg1 of db-serving-g1"))
                .anyMatch(p -> p.startsWith("trinoBackends.trino-bad"))
                .anyMatch(p -> p.startsWith("datasources.11"))
                .anyMatch(p -> p.startsWith("datasources.12"))
                .anyMatch(p -> p.startsWith("datasources.49"))
                .anyMatch(p -> p.startsWith("datasources.50"))
                .anyMatch(p -> p.startsWith("guardRules.49"))
                .anyMatch(p -> p.startsWith("guardRules.51"));
    }

    @Test
    void servingGroupsMustMatchTheEntryAndDataSourceEngineBeforeRouting()
            throws Exception
    {
        ObjectNode root = (ObjectNode) MAPPER.readTree(CONSOLE_SNAPSHOT);
        ObjectNode groups = root.withObjectProperty("adapterGroups");
        ObjectNode db = (ObjectNode) groups.get("db-serving-g1");
        // These sort first and must never reserve the healthy group's slug.
        groups.set("a-analytic", db.deepCopy().put("entry", "analytic"));
        groups.set("a-unknown", db.deepCopy().put("kind", "OTHER"));
        groups.set("spark", db.deepCopy().put("groupSlug", "spark").put("kind", "SPARK"));
        ObjectNode datasources = root.withObjectProperty("datasources");
        datasources.putObject("30").put("engine", "SPARK").put("adapterGroup", "spark");
        datasources.putObject("31").put("engine", "SPARK").put("adapterGroup", "db-serving-g1");
        datasources.putObject("49").put("engine", "MYSQL").put("adapterGroup", "spark");
        Parsed parsed = ServingSnapshotParser.parse(root.toString());
        assertThat(parsed.snapshot().adapterGroups()).containsOnlyKeys("db-serving-g1", "spark");
        assertThat(parsed.snapshot().datasources()).containsOnlyKeys("10", "48", "30");
        assertThat(parsed.problems()).hasSize(4);
    }

    @Test
    void theSnapshotRecordIsNeverNull()
    {
        ServingSnapshot snap = new ServingSnapshot(null, null, null, null, null, null, null, null, null);
        assertThat(snap.version()).isEmpty();
        assertThat(snap.revokedJtis()).isEmpty();
        assertThat(snap.serviceAccounts()).isEmpty();
        assertThat(snap.datasources()).isEmpty();
        assertThat(snap.guardRules()).isEmpty();
        assertThat(snap.dedicatedGateways()).isEmpty();

        ServingSnapshot snap10 = new ServingSnapshot(null, null, null, null, null, null, null, null, null, null);
        assertThat(snap10.dedicatedGateways()).isEmpty();
    }

    private static void assertInvalid(String json, String reason)
    {
        assertThatThrownBy(() -> ServingSnapshotParser.parse(json))
                .as(json)
                .isInstanceOf(InvalidSnapshotException.class)
                .hasMessage(reason);
    }

    private static String without(String part)
    {
        try {
            ObjectNode root = (ObjectNode) MAPPER.readTree(CONSOLE_SNAPSHOT);
            root.remove(part);
            return root.toString();
        }
        catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String with(String part, Object value)
    {
        try {
            ObjectNode root = (ObjectNode) MAPPER.readTree(CONSOLE_SNAPSHOT);
            root.set(part, MAPPER.valueToTree(value));
            return root.toString();
        }
        catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
