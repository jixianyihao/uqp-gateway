package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.workspace.ConsoleInternalClient.IdentitySnapshot;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.auth.WorkspaceAuth.AuthenticatedUser;
import io.uqp.workspace.domain.engineering.QualityObservationStore.Receipt;
import io.uqp.workspace.domain.governance.ApprovalStore;
import io.uqp.workspace.domain.governance.EtlRelease;
import io.uqp.workspace.domain.governance.ScheduledRunRegistry;
import io.uqp.workspace.support.PrepSqlCompiler;
import org.flywaydb.core.Flyway;
import org.jdbi.v3.core.Jdbi;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.function.Executable;
import org.postgresql.ds.PGSimpleDataSource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QualityObservationStoreTest
{
    private static final String DAG = EtlRelease.gitDagId("ops", "job");
    private static final String BIG = Long.toString(Long.MAX_VALUE);

    private static ObjectNode receipt()
    {
        return WorkspaceJson.MAPPER.createObjectNode().put("tenant", "ops").put("jobId", "job").put("runId", "run")
                .put("approvalId", "approval").put("payloadSha256", "a".repeat(64)).put("servicePrincipalClientId", "runner")
                .put("taskKey", "quality_valid_counts").put("ruleKey", "valid_counts").put("ruleSha256", "b".repeat(64))
                .put("attempt", 1).put("policy", "FAIL").put("outcome", "BLOCKED").put("inputCount", BIG).put("invalidCount", "1234");
    }

    private static void error(int status, String code, Executable operation)
    {
        var failure = assertThrows(WorkspaceApiException.class, operation);
        assertEquals(status, failure.status());
        assertEquals(code, failure.code());
    }

    @Test
    void decimalCountsStayExactAndMissingCountsRemainUnknown()
    {
        var full = Receipt.parse(receipt());
        assertEquals(Long.MAX_VALUE, full.inputCount());
        for (String policy : List.of("KEEP", "DROP")) {
            assertEquals(1234L, Receipt.parse(receipt().put("policy", policy).put("outcome", "VIOLATIONS")).invalidCount());
        }
        var empty = Receipt.parse(receipt().put("outcome", "PASSED").put("inputCount", "0").put("invalidCount", "0"));
        assertEquals(0L, empty.inputCount());
        var unknown = receipt();
        unknown.remove(List.of("inputCount", "invalidCount"));
        assertNull(Receipt.parse(unknown).inputCount());
        assertNull(Receipt.parse(unknown.put("outcome", "UNAVAILABLE")).invalidCount());
        error(400, "INVALID_QUALITY_RECEIPT", () -> Receipt.parse(unknown.put("outcome", "PASSED")));
    }

    @Test
    void strictReceiptRejectsExtraFieldsAndImpossibleCombinations()
    {
        for (var field : receipt().properties()) {
            error(400, "INVALID_QUALITY_RECEIPT", () -> Receipt.parse(receipt().without(field.getKey())));
            error(400, "INVALID_QUALITY_RECEIPT", () -> Receipt.parse(receipt().putNull(field.getKey())));
        }
        for (String invalid : List.of("01", "-1", " 0", "1.5", "2e3", "+5", "9223372036854775808")) {
            error(400, "INVALID_QUALITY_RECEIPT", () -> Receipt.parse(receipt().put("invalidCount", invalid)));
        }
        for (var invalid : List.of(receipt().put("sql", "SELECT 1"), receipt().put("recordedAt", "tomorrow"),
                receipt().put("attempt", "1"), receipt().put("attempt", 0), receipt().put("attempt", 1.5),
                receipt().put("attempt", Long.MAX_VALUE), receipt().put("inputCount", 1234),
                receipt().put("inputCount", "1233"), receipt().put("policy", "DROP"),
                receipt().put("invalidCount", "0"), receipt().put("outcome", "PASSED"),
                receipt().put("outcome", "UNAVAILABLE"), receipt().put("outcome", "VIOLATIONS"),
                receipt().put("payloadSha256", "A".repeat(64)), receipt().put("ruleSha256", "0".repeat(63)),
                receipt().put("taskKey", "quality.bad"), receipt().put("ruleKey", "a".repeat(41)))) {
            error(400, "INVALID_QUALITY_RECEIPT", () -> Receipt.parse(invalid));
        }
    }

    @Nested
    @EnabledIfEnvironmentVariable(named = "UQP_WORKSPACE_TEST_PG_URL", matches = "jdbc:postgresql:.+")
    class Postgres
    {
        private final String schema = "ws_quality_" + UUID.randomUUID().toString().replace("-", "");
        private Jdbi db;
        private QualityObservationStore store;
        private final ObjectNode body = receipt();
        private final ObjectNode release = WorkspaceJson.MAPPER.createObjectNode();
        private final ObjectNode dispatch = WorkspaceJson.MAPPER.createObjectNode();
        private final AuthenticatedUser owner = user("alice", "ops");

        @BeforeEach
        void setup()
        {
            var data = new PGSimpleDataSource();
            data.setUrl(System.getenv("UQP_WORKSPACE_TEST_PG_URL"));
            data.setUser(System.getenv().getOrDefault("UQP_WORKSPACE_TEST_PG_USER", System.getenv().getOrDefault("UQP_TEST_PG_USER", "postgres")));
            data.setPassword(System.getenv().getOrDefault("UQP_WORKSPACE_TEST_PG_PASSWORD", System.getenv().getOrDefault("UQP_TEST_PG_PASSWORD", "")));
            db = Jdbi.create(data);
            db.useHandle(h -> h.execute("CREATE SCHEMA " + schema));
            data.setCurrentSchema(schema);
            Flyway.configure().dataSource(data).schemas(schema).load().migrate();
            store = new QualityObservationStore(db);
            var plan = PrepSqlCompiler.plan(WorkspaceJson.tryParse("""
                    {"sourceEngine":"TRINO","sourceCatalog":"datalake","sourceSchema":"terminal_ops",
                     "sourceTable":"fold_fingerprint","steps":[{"type":"QUALITY","action":"FAIL",
                       "ruleKey":"valid_counts","column":"successes","op":"<=","otherColumn":"attempts"}]}
                    """), PrepSqlCompiler.Purpose.JOB);
            var tasks = release.put("tenant", "ops").put("jobId", "job").put("dagId", DAG).put("version", EtlRelease.VERSION)
                    .put("repositoryId", "warehouse").put("servicePrincipalId", "sp").put("servicePrincipalClientId", "runner")
                    .put("maxRetries", 2).putArray("tasks");
            var task = tasks.addObject().put("taskKey", "quality_valid_counts").put("name", "校验样本").put("cid", "10")
                    .put("queryId", "").put("catalog", "datalake").put("schema", "terminal_ops").put("readOnly", true)
                    .put("sql", (String) plan.qualityChecks().getFirst().get("sql")).put("engine", "TRINO");
            task.putArray("dependsOn");
            var ruleSha = QualityBinding.digest(task, "valid_counts", "FAIL");
            task.putObject("quality").put("ruleKey", "valid_counts").put("policy", "FAIL").put("ruleSha256", ruleSha);
            tasks.addObject().put("taskKey", "prepared_result").put("sql", plan.sql())
                    .putArray("dependsOn").add("quality_valid_counts");
            body.put("ruleSha256", ruleSha);
            dispatch.put("scheduler", "AIRFLOW3").put("airflowRunId", "uqp_run").put("airflowDagId", DAG)
                    .put("approvalId", "approval").put("airflowState", "failed").put("status", "FAILED")
                    .put("businessDate", "2026-12-13").put("airflowLog", "REDACTED_BY_TEST");
            db.useTransaction(h -> {
                h.execute("""
                        INSERT INTO ws_principal (id,tenant,kind,oauth_sub,oauth_client_id,account)
                        VALUES ('sp','ops','SERVICE_PRINCIPAL','sp:runner','runner','etl')
                        """);
                // A new publication must not sever the link to a historical execution.
                h.execute("INSERT INTO ws_job (id,tenant,name,owner,approved_approval_id) VALUES ('job','ops','维测','alice','new')");
                h.execute("""
                        INSERT INTO ws_approval (id,tenant,kind,title,status,requester_account,payload_sha256,git_job_id)
                        VALUES ('approval','ops','ETL_RELEASE','维测','EXECUTED','alice',?,'job')
                        """, "0".repeat(64));
                h.execute("""
                        INSERT INTO ws_job_run (id,job_id,job_name,tenant,triggered_by,status,git_release_id)
                        VALUES ('run','job','维测','ops','alice','FAILED','approval')
                        """);
            });
            saveSnapshot();
        }

        private void saveSnapshot()
        {
            String raw = ApprovalStore.canonicalJson(release);
            String digest = ApprovalStore.sha256Hex(raw);
            body.put("payloadSha256", digest);
            dispatch.put("payloadSha256", digest);
            db.useHandle(h -> h.execute("UPDATE ws_approval SET payload_json=?, payload_sha256=?", raw, digest));
            saveDispatch();
        }

        private void saveDispatch()
        {
            db.useHandle(h -> h.execute("UPDATE ws_job_run SET status=?,task_results_json=?",
                    dispatch.path("status").asText(), WorkspaceJson.write(List.of(dispatch))));
        }

        @AfterEach
        void cleanup()
        {
            if (db != null) db.useHandle(h -> h.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE"));
        }

        private JsonNode history(AuthenticatedUser user, int limit)
        {
            return WorkspaceJson.MAPPER.valueToTree(store.history(user, "job", limit));
        }

        @Test
        void resolvesOnlyTheFrozenQualityTaskAndRechecksTheServicePrincipalOnReplay()
        {
            var target = body.deepCopy();
            target.remove(List.of("ruleKey", "ruleSha256", "attempt", "policy", "outcome", "inputCount", "invalidCount"));
            assertEquals(release.at("/tasks/0"), store.resolveTask(target));
            error(400, "INVALID_QUALITY_RECEIPT", () -> store.resolveTask(target.deepCopy().put("sql", "SELECT 42")));
            error(409, "QUALITY_BINDING_MISMATCH", () -> store.resolveTask(target.deepCopy().put("taskKey", "prepared_result")));
            for (var altered : List.of(body.deepCopy().put("jobId", "another"), body.deepCopy().put("tenant", "hr"),
                    body.deepCopy().put("taskKey", "prepared_result"), body.deepCopy().put("approvalId", "new"),
                    body.deepCopy().put("runId", "another"), body.deepCopy().put("payloadSha256", "e".repeat(64)),
                    body.deepCopy().put("ruleKey", "other"), body.deepCopy().put("ruleSha256", "e".repeat(64)),
                    body.deepCopy().put("attempt", 4), body.deepCopy().put("policy", "DROP").put("outcome", "VIOLATIONS"))) {
                error(409, "QUALITY_BINDING_MISMATCH", () -> store.record(altered));
            }
            error(403, "QUALITY_RECEIPT_FORBIDDEN", () -> store.record(body.deepCopy().put("servicePrincipalClientId", "rogue")));
            assertTrue(history(owner, 30).at("/runs/0/observations").isEmpty());
            assertEquals(Map.of("created", true), store.record(body));
            db.useHandle(h -> h.execute("UPDATE ws_principal SET status='SUSPENDED'"));
            error(403, "QUALITY_RECEIPT_FORBIDDEN", () -> store.resolveTask(target));
            error(403, "QUALITY_RECEIPT_FORBIDDEN", () -> store.record(body));
            db.useHandle(h -> h.execute("UPDATE ws_principal SET status='ACTIVE'"));
            db.useHandle(h -> h.execute("UPDATE ws_approval SET payload_json=payload_json || ' '"));
            error(409, "QUALITY_BINDING_MISMATCH", () -> store.record(body));
            ((ObjectNode) release.at("/tasks/0")).put("sql", "SELECT 42");
            saveSnapshot();
            error(409, "QUALITY_BINDING_MISMATCH", () -> store.record(body));
        }

        @Test
        void earlyAmbiguousAndRejectedDispatchesCannotReportCounts()
        {
            db.useHandle(h -> h.execute("UPDATE ws_job_run SET status='RUNNING',task_results_json='[]'"));
            error(409, "QUALITY_RUN_NOT_READY", () -> store.record(body));
            dispatch.put("status", "RUNNING").put("airflowState", "unknown");
            saveDispatch();
            error(409, "QUALITY_RUN_NOT_READY", () -> store.record(body));
            for (String state : List.of("dispatch_rejected", "release_changed", "success")) {
                dispatch.put("status", "FAILED").put("airflowState", state);
                saveDispatch();
                error(409, "QUALITY_BINDING_MISMATCH", () -> store.record(body));
            }
            dispatch.put("airflowState", "failed").put("error", "submission rejected");
            saveDispatch();
            error(409, "QUALITY_BINDING_MISMATCH", () -> store.record(body));
            dispatch.remove("error");
            dispatch.put("status", "RUNNING").put("airflowState", "running").put("airflowRunId", "uqp_other");
            saveDispatch();
            error(409, "QUALITY_BINDING_MISMATCH", () -> store.record(body));
            dispatch.put("airflowRunId", "uqp_run");
            saveDispatch();
            assertEquals(Map.of("created", true), store.record(body));
        }

        @Test
        void scheduledReceiptsRequireTheExactAirflowMapping()
        {
            String source = "scheduled__2026-12-13T00:00:00+00:00";
            String run = ScheduledRunRegistry.workspaceRunId("ops", "job", source);
            db.useHandle(h -> h.execute("UPDATE ws_job_run SET trigger_type='SCHEDULED',id=?", run));
            body.put("runId", run);
            dispatch.put("airflowRunId", source.replace("13T", "12T"));
            saveDispatch();
            error(409, "QUALITY_BINDING_MISMATCH", () -> store.record(body));
            dispatch.put("airflowRunId", source);
            saveDispatch();
            assertEquals(Map.of("created", true), store.record(body));
        }

        @Test
        void duplicateRacesWriteOnceConflictingResultsAreAuditedAndRetentionCascades() throws Exception
        {
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                var a = pool.submit(() -> store.record(body).get("created"));
                var b = pool.submit(() -> store.record(body).get("created"));
                assertEquals(Set.of(true, false), Set.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS)));
            }
            error(409, "QUALITY_RECEIPT_CONFLICT", () -> store.record(body.deepCopy().put("invalidCount", "9876")));
            var audit = db.withHandle(h -> h.createQuery("""
                    SELECT detail_json FROM ws_audit_log WHERE action='QUALITY_RECEIPT_CONFLICT'
                      AND tenant='ops' AND resource_id='run' AND approval_id='approval' AND principal_id='sp' AND account='etl'
                    """).mapTo(String.class).one());
            assertTrue(audit.contains("quality_valid_counts"));
            assertFalse(audit.contains("9876") || audit.contains("1234") || audit.contains("SELECT"));
            var rows = history(owner, 10).at("/runs/0/observations");
            assertEquals(1, rows.size());
            assertEquals(BIG, rows.at("/0/inputCount").textValue());
            assertEquals("1234", rows.at("/0/invalidCount").textValue());
            db.useHandle(h -> h.execute("DELETE FROM ws_job_run"));
            assertTrue(db.withHandle(h -> h.createQuery("SELECT run_id FROM ws_quality_observation")
                    .mapTo(String.class).list()).isEmpty());
        }

        @Test
        void jobVisibilityAndLogAccessGateCountsAndEmptyRunsCountTowardsTheLimit()
        {
            store.record(body);
            var unknown = body.deepCopy().put("attempt", 2).put("outcome", "UNAVAILABLE");
            unknown.remove(List.of("inputCount", "invalidCount"));
            assertEquals(Map.of("created", true), store.record(unknown));
            assertEquals(Map.of("created", false), store.record(unknown));
            var reader = user("reader", "ops");
            error(404, "NOT_FOUND", () -> history(reader, 30));
            error(404, "NOT_FOUND", () -> history(user("alice", "hr"), 30));
            error(400, "INVALID_QUALITY_LIMIT", () -> history(owner, 101));
            db.useHandle(h -> h.execute("""
                    INSERT INTO ws_acl (id,tenant,resource_kind,resource_id,grantee_kind,grantee_id,permission,granted_by,job_log)
                    VALUES ('grant','ops','job','job','USER','reader','VIEWER','alice',true)
                    """));
            var full = history(reader, 30);
            assertTrue(full.path("canViewCounts").asBoolean());
            assertEquals("2026-12-13", full.at("/runs/0/businessDate").textValue());
            assertEquals("BLOCKED", full.at("/runs/0/observations/0/outcome").textValue());
            var missing = full.at("/runs/0/observations/1");
            assertEquals("UNAVAILABLE", missing.path("outcome").textValue());
            assertFalse(missing.has("inputCount") || missing.has("invalidCount"));
            assertFalse(full.toString().contains("SELECT") || full.toString().contains("REDACTED_BY_TEST"));
            db.useHandle(h -> h.execute("UPDATE ws_acl SET job_log=false"));
            var limited = history(reader, 30);
            assertFalse(limited.path("canViewCounts").asBoolean());
            assertTrue(limited.at("/runs/0/observations/0/blocked").asBoolean());
            assertTrue(limited.at("/runs/0/observations/1/blocked").asBoolean());
            for (var row : limited.at("/runs/0/observations")) {
                assertEquals(6, row.size());
                for (String key : List.of("taskKey", "ruleKey", "ruleSha256", "attempt", "recordedAt", "blocked")) {
                    assertTrue(row.hasNonNull(key));
                }
            }
            db.useHandle(h -> h.execute("""
                    INSERT INTO ws_job_run (id,job_id,job_name,tenant,triggered_by,status,started_at)
                    SELECT 'old-' || n, 'job','维测','ops','alice','FAILED', now() - n * INTERVAL '1 day'
                    FROM generate_series(1, 101) n
                    """));
            for (int limit : List.of(10, 30, 100)) {
                var runs = history(reader, limit).path("runs");
                assertEquals(limit, runs.size());
                assertEquals(2, runs.at("/0/observations").size());
                assertEquals("old-" + (limit - 1), runs.get(limit - 1).path("runId").asText());
                assertTrue(runs.get(limit - 1).path("observations").isEmpty());
            }
            db.useHandle(h -> h.execute("DELETE FROM ws_acl"));
            error(404, "NOT_FOUND", () -> history(reader, 30));
        }
    }

    private static AuthenticatedUser user(String account, String tenant)
    {
        return new AuthenticatedUser(null, new IdentitySnapshot(account, List.of(), tenant, tenant, "",
                1, 1, "", false, "", false, List.of(), List.of(), null, 60, ""));
    }
}
