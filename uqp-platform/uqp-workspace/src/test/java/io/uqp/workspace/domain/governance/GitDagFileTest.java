package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.abort;

class GitDagFileTest
{
    private static final String DIGEST = "ab".repeat(32);
    private static final String SQL = "SELECT '{{ dag_run.conf.sql }}', '中文', '\\\\', '\"\"\"'\n-- {% endraw %}\n'); raise RuntimeError() #";

    private static ObjectNode payload()
    {
        ObjectNode plan = WorkspaceJson.MAPPER.createObjectNode()
                .put("version", "uqp.etl.v1").put("dagId", "uqp_sales").put("runnerDagId", "enterprise_runner")
                .put("tenant", "sales").put("projectId", "p1").put("jobId", "job1")
                .put("servicePrincipalId", "sp1").put("servicePrincipalClientId", "sales.batch")
                .put("timezone", "Asia/Shanghai").put("scheduleCron", "0 2 * * MON-FRI")
                .put("maxRetries", 2).put("timeoutSec", 300);
        var tasks = plan.putArray("tasks");
        tasks.addObject().put("name", "读取 {{ ds }}").put("sql", SQL).put("engine", "TRINO").put("readOnly", true)
                .put("cid", "10").put("catalog", "lake").put("schema", "sales").put("queryId", "q1");
        tasks.addObject().put("name", "写入").put("sql", "INSERT INTO t SELECT 1").put("engine", "SPARK").put("readOnly", false)
                .put("cid", "").put("catalog", "").put("schema", "sales").put("queryId", "");
        return plan;
    }

    private static String render(JsonNode payload)
    {
        return GitDagFile.render(payload, DIGEST, "apr1");
    }

    @Test
    void preservesOrderedSqlAsDataAndExcludesCredentials()
            throws IOException
    {
        ObjectNode plan = payload();
        String source = render(plan);
        plan.put("account", "alice").put("bearerToken", "private").put("sessionCookie", "session");
        ((ObjectNode) plan.at("/tasks/0")).put("token", "private");
        assertEquals(source, render(plan));
        assertFalse(source.contains("{{"));
        assertFalse(source.contains("raise RuntimeError"));
        assertTrue(source.contains("\"uqp-sha256:" + DIGEST + "\""));
        assertTrue(source.contains("conf=_approved_conf"));
        assertTrue(source.contains("wait_for_completion=True"));
        assertTrue(source.contains("reset_dag_run=False"));
        var encoded = Pattern.compile("b64decode\\(\"([A-Za-z0-9+/=]+)\"\\)").matcher(source);
        assertTrue(encoded.find());
        JsonNode release = WorkspaceJson.MAPPER.readTree(Base64.getDecoder().decode(encoded.group(1)));
        assertEquals(payload().put("approvalId", "apr1").put("payloadSha256", DIGEST), release);
    }

    @Test
    void validatesSchedulesAndRunnerSettingsBeforePublishing()
    {
        for (String cron : List.of("", "@daily", "0 2 29 FEB *", "*/15 8-18 * JAN,JUN MON-FRI", "0 2 * * 1-5")) {
            render(payload().put("scheduleCron", cron).putNull("projectId"));
        }
        for (String cron : List.of("not a cron", "@unsupported", "0 0 * * * *", "60 0 * * *", "0 24 * * *",
                "0 2 30 FEB *", "0 2 * 13 *", "0 2 * * AAA", "*/0 * * * *", "0 0 * * 1,,2", "0 0 * * 7-1")) {
            assertThrows(WorkspaceApiException.class, () -> render(payload().put("scheduleCron", cron)), cron);
        }
        for (ObjectNode invalid : List.of(payload().put("timezone", "Invalid/Zone"), payload().put("timezone", "+08:00"),
                payload().put("maxRetries", -1), payload().put("timeoutSec", 0), payload().put("runnerDagId", "uqp_sales"),
                payload().put("runnerDagId", "{{ ds }}"), payload().put("servicePrincipalClientId", ""), payload().putNull("tasks"))) {
            assertEquals(400, assertThrows(WorkspaceApiException.class, () -> render(invalid)).status());
        }
        assertThrows(WorkspaceApiException.class, () -> GitDagFile.render(payload(), DIGEST + "\"", "apr1"));
    }

    @Test
    void generatedPythonBindsOnlyTheApprovedReleaseAndRejectsStaleRuns()
            throws Exception
    {
        // Exercise the generated source with inert import stubs. No scheduler, network or credentials are needed.
        String check = """
                import ast, json, sys
                from contextlib import nullcontext
                from types import SimpleNamespace

                sys.modules["airflow.sdk"] = SimpleNamespace(DAG=lambda **kw: nullcontext(kw))
                calls = []
                sys.modules["airflow.providers.standard.operators.trigger_dagrun"] = SimpleNamespace(
                    TriggerDagRunOperator=lambda **kw: calls.append(kw))
                sys.modules["pendulum"] = SimpleNamespace(datetime=lambda y, m, d, tz: tz)
                keys = {}
                for source, dag_id, cron, sql in json.load(sys.stdin):
                    ns = {}
                    exec(compile(ast.parse(source), "release.py", "exec"), ns)
                    dag = ns["dag"]
                    assert dag["dag_id"] == dag_id and dag["schedule"] == cron
                    assert dag["start_date"] == "Asia/Shanghai" and not dag["catchup"]
                    assert not dag["is_paused_upon_creation"] and dag["max_active_runs"] == 1
                    assert all(len(t) <= 100 for t in dag["tags"])
                    assert len(calls) == 1
                    op = calls.pop()
                    assert op["trigger_dag_id"] == "enterprise_runner" and op["wait_for_completion"]
                    assert not op["reset_dag_run"] and not op["skip_when_already_exists"]
                    assert op["execution_timeout"].total_seconds() == 300 and op["retries"] == 2
                    run = SimpleNamespace(conf={})
                    ctx = {"dag_run": run, "run_id": "scheduled__2026-12-12"}
                    approved = op["conf"](context=ctx, jinja_env=None)
                    assert approved["tasks"][0]["sql"] == sql
                    run.conf = {"tasks": [], "servicePrincipalId": "other", "payloadSha256": approved["payloadSha256"]}
                    assert op["conf"](context=ctx, jinja_env=None) == approved
                    key = op["trigger_run_id"]
                    assert approved["runId"] == key(ctx, None) and approved["sourceRunId"] == ctx["run_id"]
                    keys[dag_id] = approved["runId"]
                    assert key(ctx, None) == key(dict(ctx, try_number=2), None)
                    assert key(ctx, None) != key(dict(ctx, run_id="manual__next"), None)
                    run.conf["payloadSha256"] = "stale"
                    try:
                        op["conf"](context=ctx, jinja_env=None)
                        raise AssertionError("Stale release accepted")
                    except ValueError:
                        pass
                assert keys["uqp_sales"] != keys["uqp_other"]
                """;
        Process python;
        try {
            python = new ProcessBuilder("python3", "-I", "-S", "-B", "-c", check).redirectErrorStream(true).start();
        }
        catch (IOException e) {
            abort("Python 3 unavailable for DAG syntax check");
            return;
        }
        try {
            var cases = WorkspaceJson.MAPPER.createArrayNode();
            cases.addArray().add(render(payload())).add("uqp_sales").add("0 2 * * MON-FRI").add(SQL);
            cases.addArray().add(render(payload().put("dagId", "uqp_other"))).add("uqp_other").add("0 2 * * MON-FRI").add(SQL);
            cases.addArray().add(render(payload().put("scheduleCron", ""))).add("uqp_sales").addNull().add(SQL);
            try (var input = python.getOutputStream()) {
                input.write(WorkspaceJson.MAPPER.writeValueAsBytes(cases));
            }
            assertTrue(python.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, python.exitValue(), new String(python.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        }
        finally {
            if (python.isAlive()) python.destroyForcibly();
        }
    }
}
