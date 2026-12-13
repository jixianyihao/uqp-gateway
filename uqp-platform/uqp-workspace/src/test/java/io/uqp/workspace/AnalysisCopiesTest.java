package io.uqp.workspace;

import io.uqp.workspace.ConsoleInternalClient.IdentitySnapshot;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.ai.AiStore;
import io.uqp.workspace.domain.engineering.EngineeringStore;
import io.uqp.workspace.domain.ml.MlStore;
import io.uqp.workspace.support.ResourceAclService;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.postgresql.ds.PGSimpleDataSource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_PG_URL", matches = "jdbc:postgresql:.+")
class AnalysisCopiesTest
{
    private final String schema = "ws_copies_" + UUID.randomUUID().toString().replace("-", "");
    private final AuthenticatedUser owner = user("alice");
    private final AuthenticatedUser reader = user("bob");
    private Jdbi db;

    @BeforeEach
    void start()
    {
        var data = new PGSimpleDataSource();
        data.setUrl(System.getenv("UQP_WORKSPACE_TEST_PG_URL"));
        data.setUser(System.getenv().getOrDefault("UQP_TEST_PG_USER", "postgres"));
        data.setPassword(System.getenv().getOrDefault("UQP_TEST_PG_PASSWORD", ""));
        db = Jdbi.create(data);
        db.useHandle(h -> h.execute("CREATE SCHEMA " + schema));
        data.setCurrentSchema(schema);
        Flyway.configure().dataSource(data).schemas(schema).load().migrate();
    }

    @AfterEach
    void stop()
    {
        if (db != null) {
            db.useHandle(h -> h.execute("DROP SCHEMA " + schema + " CASCADE"));
        }
    }

    @Test
    void featureSamplesAreForOneResponseOnly()
    {
        MlStore ml = new MlStore(db);
        var feature = ml.createFeatureTable("sales", "alice", WorkspaceJson.tryParse("""
                {"name":"Orders","cid":"1","tableName":"orders"}
                """));
        String id = (String) feature.get("id");
        db.useHandle(h -> h.execute("UPDATE ws_feature_table SET last_profile_json = '{\"legacy\":42}'"));
        assertNull(ml.requireFeature(reader, id, "VIEWER").get("lastProfile"));
        var profile = Map.<String, Object>of("sampleRows", List.of(List.of("fresh")));
        assertEquals(profile, ml.featureProfileResponse(reader, id, profile).get("lastProfile"));
        for (var user : List.of(owner, reader)) {
            assertNull(ml.listFeatureTables(user).getFirst().get("lastProfile"));
            assertNull(ml.requireFeature(user, id, "VIEWER").get("lastProfile"));
        }
        assertFalse(db.withHandle(h -> h.createQuery("SELECT last_profile_json FROM ws_feature_table")
                .mapTo(String.class).one()).contains("fresh"));
        denyReader("feature", id);
        assertTrue(ml.listFeatureTables(reader).isEmpty());
        assertThrows(WorkspaceApiException.class, () -> ml.featureProfileResponse(reader, id, profile));
    }

    @Test
    void ingestionReturnsTheCurrentProbeWithoutReplayingCountsOrErrors()
    {
        EngineeringStore engineering = new EngineeringStore(db);
        String id = (String) engineering.createIngestionPipeline("sales", "alice", WorkspaceJson.tryParse("""
                {"name":"Orders","sourceConfig":{"user":"private-account"}}
                """)).get("id");
        db.useHandle(h -> h.execute("UPDATE ws_ingestion_pipeline SET last_rows=42, last_message='legacy result'"));
        assertEquals(Map.of(), engineering.requirePipeline(reader, id, "VIEWER").get("sourceConfig"));
        var response = engineering.updateIngestionProbeResult(reader, id, "HEALTHY", 97, "current result");
        assertEquals(97L, response.get("lastRows"));
        assertEquals("current result", response.get("lastMessage"));
        for (var user : List.of(owner, reader)) {
            var pipeline = engineering.listIngestionPipelines(user).getFirst();
            assertNull(pipeline.get("lastMessage"));
            assertNull(pipeline.get("lastRows"));
        }
        assertThrows(WorkspaceApiException.class, () -> engineering.deleteIngestionPipeline(reader, id));
        denyReader("ingestion", id);
        assertTrue(engineering.listIngestionPipelines(reader).isEmpty());
        assertThrows(WorkspaceApiException.class, () -> engineering.requirePipeline(reader, id, "VIEWER"));
    }

    @Test
    void onlyVisibleAgentsCanRunAndPrivateConversationIdsCannotBeReused()
    {
        AiStore ai = new AiStore(db);
        String id = (String) ai.createAgent("sales", "alice", WorkspaceJson.tryParse("{\"name\":\"orders\"}")).get("id");
        assertEquals(id, ai.requireAgent(reader, id, "VIEWER").get("id"));
        denyReader("agent", id);
        assertTrue(ai.listAgents(reader).isEmpty());
        assertThrows(WorkspaceApiException.class, () -> ai.requireAgent(reader, id, "VIEWER"));

        var session = WorkspaceJson.tryParse("""
                {"id":"private","messages":[{"content":"private message"}]}
                """);
        ai.savePlaygroundSession("sales", "alice", session);
        assertEquals(404, assertThrows(WorkspaceApiException.class, () ->
                ai.savePlaygroundSession("sales", "bob", session)).status());
        assertEquals(404, assertThrows(WorkspaceApiException.class, () ->
                ai.savePlaygroundSession("other", "alice", session)).status());
        assertTrue(ai.listPlaygroundSessions("sales", "bob").isEmpty());
        assertEquals(1, ai.listPlaygroundSessions("sales", "alice").size());
    }

    private void denyReader(String kind, String id)
    {
        new ResourceAclService(db).replaceAcl("sales", "alice", false, kind, id,
                List.of(Map.of("granteeKind", "USER", "granteeId", "another", "permission", "VIEWER")));
    }

    private static AuthenticatedUser user(String account)
    {
        return new AuthenticatedUser(null, new IdentitySnapshot(account, List.of(), "sales", "sales", "",
                1, 1, "", false, "", false, List.of(), List.of(), null, 60, ""));
    }
}
