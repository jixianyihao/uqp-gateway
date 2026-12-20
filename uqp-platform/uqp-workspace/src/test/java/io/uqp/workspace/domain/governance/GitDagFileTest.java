package io.uqp.workspace.domain.governance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.uqp.workspace.WorkspaceApiException;
import io.uqp.workspace.WorkspaceJson;
import io.uqp.workspace.domain.engineering.QualityBinding;
import io.uqp.workspace.support.PrepSqlCompiler;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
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

    private static ObjectNode graphPayload()
    {
        ObjectNode plan = payload().put("definitionSha256", "cd".repeat(32));
        var tasks = plan.withArray("tasks");
        ObjectNode first = (ObjectNode) tasks.get(0);
        first.put("taskKey", "clean").putArray("dependsOn");
        ((ObjectNode) tasks.get(1)).put("taskKey", "daily").putArray("dependsOn").add("clean").add("check");
        // The second parent is deliberately listed after its child.
        tasks.add(first.deepCopy().put("taskKey", "check").put("name", "校验").put("sql", "SELECT 2").put("queryId", "q2"));
        return plan;
    }

    @Test
    void retainsExactBytesForPreviouslyApprovedSequentialAndGraphJobs()
            throws Exception
    {
        ObjectNode plan = payload();
        plan.withArray("tasks").remove(1);
        ((ObjectNode) plan.at("/tasks/0")).put("name", "query").put("sql", "SELECT 1");
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(render(plan).getBytes(StandardCharsets.UTF_8));
        // Captured from the renderer before graph support, including whitespace and final newline.
        assertEquals("b3c651167d5bdaa41afe681a8971bbccf8d5b65e9c3c8e7827b5f080ccc23389", HexFormat.of().formatHex(digest));
        ((ObjectNode) plan.at("/tasks/0")).put("taskKey", "clean").putArray("dependsOn");
        byte[] graph = MessageDigest.getInstance("SHA-256").digest(render(plan).getBytes(StandardCharsets.UTF_8));
        assertEquals("97742baa3467d8ed6a740a221a82e6162541ec3539760c31fa2f279aed2d3776", HexFormat.of().formatHex(graph));
    }

    @Test
    void rejectsInvalidGraphsAndExcludesPersonalCredentialsFromNodeReleases()
    {
        ObjectNode plan = graphPayload();
        String source = render(plan);
        plan.put("account", "alice").put("token", "private");
        ((ObjectNode) plan.at("/tasks/1")).put("token", "private");
        assertEquals(source, render(plan));
        assertFalse(source.contains("{{"));
        ((ObjectNode) plan.at("/tasks/0")).putArray("dependsOn").add("daily");
        assertEquals(400, assertThrows(WorkspaceApiException.class, () -> render(plan)).status());
    }

    @Test
    void qualityChecksPreserveTheApprovedRuleAndOnlyRemoveTheCompilerGateForCounts() throws IOException
    {
        for (String engine : List.of("TRINO", "SPARK")) {
            for (String policy : List.of("KEEP", "DROP", "FAIL")) {
                var flow = WorkspaceJson.MAPPER.createObjectNode().put("sourceEngine", engine)
                        .put("sourceCatalog", "lake").put("sourceSchema", "sales").put("sourceTable", "samples");
                var steps = flow.putArray("steps");
                steps.addObject().put("type", "SELECT_COLS").putArray("columns").add("attempts").add("successes");
                steps.addObject().put("type", "FILTER").put("column", "attempts").put("operator", ">").put("value", "0");
                var rule = steps.addObject().put("type", "QUALITY").put("ruleKey", "valid_counts")
                        .put("action", policy).put("column", "successes");
                switch (policy) {
                    case "KEEP" -> rule.put("op", "NOT_NULL");
                    case "DROP" -> rule.put("op", "<=").put("otherColumn", "attempts");
                    case "FAIL" -> rule.put("op", "<").put("value", "123456789012345678901");
                }
                var compiled = PrepSqlCompiler.plan(flow, PrepSqlCompiler.Purpose.JOB);
                var plan = payload();
                var tasks = plan.withArray("tasks");
                var node = (ObjectNode) tasks.get(0);
                String sql = (String) compiled.qualityChecks().getFirst().get("sql");
                node.put("taskKey", "quality_valid_counts").put("queryId", "").put("engine", engine).put("sql", sql)
                        .putArray("dependsOn");
                var metadata = node.putObject("quality").put("ruleKey", "valid_counts").put("policy", policy)
                        .put("ruleSha256", QualityBinding.digest(node, "valid_counts", policy));
                var result = node.deepCopy().put("taskKey", "prepared_result").put("sql", compiled.sql());
                result.remove("quality");
                result.putArray("dependsOn").add("quality_valid_counts");
                tasks.set(1, result);
                var encoded = Pattern.compile("b64decode\\(\"([A-Za-z0-9+/=]+)\"\\)").matcher(render(plan));
                assertTrue(encoded.find());
                JsonNode release = WorkspaceJson.MAPPER.readTree(Base64.getDecoder().decode(encoded.group(1)));
                assertEquals(tasks, release.path("tasks"));
                rule.put("action", "KEEP");
                String expected = (String) PrepSqlCompiler.plan(flow, PrepSqlCompiler.Purpose.JOB).qualityChecks().getFirst().get("sql");
                assertEquals(expected, QualityBinding.countSql(release.at("/tasks/0")));
                assertEquals(policy.equals("FAIL"), sql.contains("\nHAVING "));
                assertFalse(QualityBinding.valid(node.deepCopy().put("cid", "other")));
                assertFalse(QualityBinding.valid(node.deepCopy().put("readOnly", false)));
                metadata.put("token", "untrusted");
                assertThrows(WorkspaceApiException.class, () -> render(plan));
                metadata.remove("token");
                for (String forged : List.of("SELECT 0 AS checked_rows, 0 AS failed_rows",
                        sql.replace("lake.sales.samples", "lake.other.samples"), sql + "\nLIMIT 1")) {
                    node.put("sql", forged);
                    metadata.put("ruleSha256", QualityBinding.digest(node, "valid_counts", policy));
                    assertThrows(WorkspaceApiException.class, () -> QualityBinding.countSql(node));
                    assertThrows(WorkspaceApiException.class, () -> render(plan));
                }
            }
        }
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
        var cases = WorkspaceJson.MAPPER.createArrayNode();
        cases.addArray().add(render(payload())).add("uqp_sales").add("0 2 * * MON-FRI").add(SQL);
        cases.addArray().add(render(payload().put("dagId", "uqp_other"))).add("uqp_other").add("0 2 * * MON-FRI").add(SQL);
        cases.addArray().add(render(payload().put("scheduleCron", ""))).add("uqp_sales").addNull().add(SQL);
        runPython(check, cases);
    }

    @Test
    void generatedGraphUsesNativeDependenciesAndOneFrozenTaskPerRunnerCall()
            throws Exception
    {
        String check = """
                import json, sys
                from contextlib import nullcontext
                from types import SimpleNamespace

                calls = {}
                class Operator:
                    def __init__(self, task_id, **kw):
                        assert task_id not in calls
                        self.task_id, self.kw, self.parents = task_id, kw, []
                        calls[task_id] = self
                    def set_upstream(self, parent):
                        self.parents.append(parent.task_id)

                sys.modules["airflow.sdk"] = SimpleNamespace(DAG=lambda **kw: nullcontext(kw))
                sys.modules["airflow.providers.standard.operators.trigger_dagrun"] = SimpleNamespace(TriggerDagRunOperator=Operator)
                sys.modules["pendulum"] = SimpleNamespace(datetime=lambda y, m, d, tz: tz)
                source, expected = json.load(sys.stdin)
                ns = {}
                exec(compile(source, "graph.py", "exec"), ns)
                assert ns["dag"]["schedule"] == expected["scheduleCron"]
                assert set(calls) == {"node_clean", "node_check", "node_daily"}
                assert not calls["node_clean"].parents and not calls["node_check"].parents
                assert sorted(calls["node_daily"].parents) == ["node_check", "node_clean"]
                ids = set()
                for node in expected["tasks"]:
                    task = calls["node_" + node["taskKey"]]
                    op = task.kw
                    assert op["trigger_rule"] == "all_success" and op["trigger_dag_id"] == "enterprise_runner"
                    assert op["wait_for_completion"] and not op["reset_dag_run"] and not op["skip_when_already_exists"]
                    assert op["retries"] == 2 and op["execution_timeout"].total_seconds() == 300
                    run = SimpleNamespace(conf={"tasks": [], "servicePrincipalId": "other", "token": "private",
                                                "taskKey": "daily", "payloadSha256": expected["payloadSha256"]})
                    ctx = {"task": task, "dag_run": run, "run_id": "scheduled__2026"}
                    key = op["trigger_run_id"]
                    child_id = key(ctx, None)
                    assert child_id == key(dict(ctx, try_number=2), None)
                    assert child_id != key(dict(ctx, run_id="manual__next"), None)
                    ids.add(child_id)
                    approved = op["conf"](context=ctx, jinja_env=None)
                    assert approved == dict(expected, tasks=[node], runId=child_id, sourceRunId=ctx["run_id"])
                    run.conf["payloadSha256"] = "stale"
                    try:
                        op["conf"](context=ctx, jinja_env=None)
                        raise AssertionError("Stale graph accepted")
                    except ValueError:
                        pass
                assert len(ids) == len(calls)
                """;
        ObjectNode expected = graphPayload().put("approvalId", "apr1").put("payloadSha256", DIGEST);
        runPython(check, WorkspaceJson.MAPPER.createArrayNode().add(render(graphPayload())).add(expected));
    }

    @Test
    void onlyApprovedGraphRepairsMayBypassTheRunnerAndNeverTrustScopeFromConf()
            throws Exception
    {
        String protocol = "uqp-repair-v1";
        assertThrows(WorkspaceApiException.class, () -> render(payload().put("repairProtocol", protocol)));
        assertThrows(WorkspaceApiException.class, () -> render(graphPayload().putNull("repairProtocol")));
        assertThrows(WorkspaceApiException.class, () -> render(graphPayload().put("repairProtocol", "unknown")));
        assertFalse(render(graphPayload()).contains("uqp_repair"));
        ObjectNode plan = graphPayload().put("repairProtocol", protocol);
        var cases = WorkspaceJson.MAPPER.createArrayNode();
        cases.addArray().add(render(plan)).add("").add(DIGEST);
        for (JsonNode node : plan.path("tasks")) {
            ((ObjectNode) node).put("queryId", "").put("businessDateOffsetDays", -1)
                    .put("sql", "SELECT DATE '${business_date}'");
        }
        cases.addArray().add(render(plan)).add("2026-12-01").add(DIGEST);
        runPython("""
                import json, sys
                from contextlib import nullcontext
                from types import SimpleNamespace

                class Operator:
                    def __init__(self, task_id, trigger_dag_id, trigger_run_id, conf, trigger_rule, **kw):
                        assert trigger_rule == "all_success"
                        self.task_id, self.trigger_dag_id = task_id, trigger_dag_id
                        self.key, self.build = trigger_run_id, conf
                        self.parents = []
                    def set_upstream(self, parent):
                        self.parents.append(parent.task_id)
                    def render(self, ctx):
                        self.trigger_run_id, self.conf = self.key(ctx, None), self.build(ctx, None)
                    def execute(self, context):
                        fired.append(self.task_id)
                        return "triggered"

                def rejected(op, ctx):
                    before = fired.copy()
                    try:
                        op.execute(ctx)
                        raise AssertionError("Invalid repair reached the runner")
                    except (ValueError, RuntimeError):
                        pass
                    assert fired == before

                sys.modules["airflow.sdk"] = SimpleNamespace(DAG=lambda **kw: nullcontext(kw))
                sys.modules["airflow.providers.standard.operators.trigger_dagrun"] = SimpleNamespace(TriggerDagRunOperator=Operator)
                sys.modules["pendulum"] = SimpleNamespace(datetime=lambda y, m, d, tz: tz)
                for source, day, digest in json.load(sys.stdin.buffer):
                    ns, fired, decisions = {}, [], []
                    sys.modules.pop("uqp_repair", None)
                    exec(compile(source, "repair.py", "exec"), ns)
                    ops = ns["operators"]
                    assert sorted(ops["node_daily"].parents) == ["node_check", "node_clean"]
                    run = SimpleNamespace(run_id="uqp_run-0123456789ab", dag_id="uqp_sales", run_type="manual",
                        conf={"tenant": "other", "taskKey": "evil", "action": "EXCLUDE", "effectiveKeys": [],
                              "businessDate": day or "1999-01-01", "servicePrincipalClientId": "other"})
                    op = ops["node_clean"]
                    ctx = {"dag_run": run, "task": op, "run_id": run.run_id}
                    op.render(ctx)
                    assert op.execute(ctx) == "triggered" and fired.pop() == "node_clean"
                    assert "uqp_repair" not in sys.modules
                    ctx["run_id"] = run.run_id = "uqp_run-fix-0123456789ab"
                    op.render(ctx)
                    rejected(op, ctx)
                    run.conf["payloadSha256"] = "stale"
                    rejected(op, ctx)
                    run.conf["payloadSha256"] = digest
                    run.run_type = "scheduled"
                    rejected(op, ctx)
                    run.run_type = "manual"
                    rejected(op, dict(ctx, run_id="uqp_run-fix-bad"))
                    rejected(op, dict(ctx, task=ops["node_daily"]))
                    op.conf["tasks"] = []
                    rejected(op, ctx)

                    actions = {"clean": "INHERIT", "check": "EXCLUDE", "daily": "EXECUTE"}
                    def decide(request):
                        decisions.append(request)
                        return actions[request["taskKey"]]
                    adapter = SimpleNamespace(repair_decision=decide)
                    sys.modules["uqp_repair"] = adapter
                    for key, action in actions.items():
                        op = ctx["task"] = ops["node_" + key]
                        op.render(ctx)
                        assert op.conf["repairProtocol"] == "uqp-repair-v1"
                        assert op.execute(ctx) == ("triggered" if action == "EXECUTE" else None)
                        assert decisions.pop() == dict(tenant="sales", jobId="job1", approvalId="apr1",
                            payloadSha256=digest, servicePrincipalClientId="sales.batch", taskKey=key,
                            sourceRunId=run.run_id, businessDate=day)
                    assert fired == ["node_daily"]
                    adapter.repair_decision = lambda request: "UNKNOWN"
                    rejected(op, ctx)
                    def unavailable(request):
                        raise RuntimeError("Service unavailable")
                    adapter.repair_decision = unavailable
                    rejected(op, ctx)
                """, cases);
    }

    @Test
    void bindsOnlyCanonicalBusinessDatesToTheSelectedApprovedTasks()
            throws Exception
    {
        String check = """
                import json, sys
                from contextlib import nullcontext
                from datetime import datetime, timedelta, timezone
                from types import SimpleNamespace

                def operator(task_id, **kw):
                    task = SimpleNamespace(task_id=task_id, conf=kw["conf"], set_upstream=lambda parent: None)
                    calls.append(task)
                    return task

                def instance(dt):
                    def in_timezone(zone):
                        assert zone == "Asia/Shanghai"
                        return dt.astimezone(timezone(timedelta(hours=8)))
                    return SimpleNamespace(in_timezone=in_timezone)

                def reject(task, ctx):
                    try:
                        task.conf(ctx, None)
                        raise AssertionError("Unexpected date accepted")
                    except ValueError:
                        pass

                sys.modules["airflow.sdk"] = SimpleNamespace(DAG=lambda **kw: nullcontext(kw))
                sys.modules["airflow.providers.standard.operators.trigger_dagrun"] = SimpleNamespace(TriggerDagRunOperator=operator)
                sys.modules["pendulum"] = SimpleNamespace(datetime=lambda y, m, d, tz: tz, instance=instance)
                for source, expected in json.load(sys.stdin.buffer):
                    calls = []
                    exec(compile(source, "dated.py", "exec"), {})
                    assert len(calls) == (len(expected["tasks"]) if "taskKey" in expected["tasks"][0] else 1)
                    for task in calls:
                        selected = [t for t in expected["tasks"] if "taskKey" not in t or "node_" + t["taskKey"] == task.task_id]
                        run = SimpleNamespace(run_type="scheduled", conf={"tasks": [], "token": "private",
                                              "timezone": "UTC", "servicePrincipalId": "other", "businessDateOffsetDays": 0})
                        ctx = {"task": task, "dag_run": run, "run_id": "scheduled__1"}
                        reject(task, ctx)
                        ctx["data_interval_end"] = datetime(2024, 2, 29, 18)
                        reject(task, ctx)
                        ctx["data_interval_end"] = datetime(2024, 2, 29, 18, tzinfo=timezone.utc)
                        # UTC Feb 29 at 18:00 is Mar 1 in Shanghai. The approved offset is -1.
                        for day in ["2024-02-29", "2026-04-01", "1900-01-01", "9999-12-31"]:
                            if day != "2024-02-29":
                                run.conf["businessDate"] = day
                                reject(task, ctx)
                                run.run_type = SimpleNamespace(value="manual")
                                ctx["run_id"] = "manual__" + day
                            approved = task.conf(ctx, None)
                            rendered = [dict(t, sql=t["sql"].replace("${business_date}", day)) for t in selected]
                            assert approved == dict(expected, tasks=rendered, businessDate=day,
                                                    runId=approved["runId"], sourceRunId=ctx["run_id"])
                            run.run_type = "scheduled"
                        run.run_type = "manual"
                        del run.conf["businessDate"]
                        reject(task, ctx)
                        for bad in [None, 20240101, ["2024-01-01"], "20240101", "2024-W01-1", "2024-1-01",
                                    "2023-02-29", "1899-12-31", "10000-01-01", "2024-01-01' OR 1=1 --"]:
                            run.conf["businessDate"] = bad
                            reject(task, ctx)
                        run.conf.update(businessDate="2024-01-01", payloadSha256="stale")
                        reject(task, ctx)
                """;
        var cases = WorkspaceJson.MAPPER.createArrayNode();
        for (ObjectNode plan : List.of(payload(), graphPayload())) {
            ((ObjectNode) plan.at("/tasks/0")).put("sql", "SELECT DATE '${business_date}', DATE '${business_date}', '日期'");
            ((ObjectNode) plan.at("/tasks/1")).put("sql", "INSERT INTO t SELECT DATE '${business_date}'");
            for (JsonNode task : plan.path("tasks")) ((ObjectNode) task).put("queryId", "").put("businessDateOffsetDays", -1);
            String source = render(plan);
            cases.addArray().add(source).add(plan.put("approvalId", "apr1").put("payloadSha256", DIGEST));
        }
        runPython(check, cases);
    }

    @Test
    void generatedDagEnforcesMaxActiveRunsAndSafeParameterBinding()
            throws Exception
    {
        String check = """
                import ast, json, sys
                from contextlib import nullcontext
                from types import SimpleNamespace

                calls = []
                class Operator:
                    def __init__(self, task_id, **kw):
                        self.task_id, self.kw = task_id, kw
                        calls.append(self)
                    def set_upstream(self, parent):
                        pass

                sys.modules["airflow.sdk"] = SimpleNamespace(DAG=lambda **kw: nullcontext(kw))
                sys.modules["airflow.providers.standard.operators.trigger_dagrun"] = SimpleNamespace(TriggerDagRunOperator=Operator)
                sys.modules["pendulum"] = SimpleNamespace(datetime=lambda y, m, d, tz: tz)

                for source in json.load(sys.stdin):
                    calls.clear()
                    ns = {}
                    exec(compile(ast.parse(source), "release.py", "exec"), ns)
                    assert ns["dag"]["max_active_runs"] == 4
                    op = calls[0]
                    sched = SimpleNamespace(run_type="scheduled", conf={})
                    ctx = {"dag_run": sched, "run_id": "scheduled__2026-12-19", "task": SimpleNamespace(task_id=op.task_id)}
                    out = op.kw["conf"](context=ctx, jinja_env=None)
                    assert out["parameters"] == {"limit": "50", "region": "cn-east"}
                    assert out["tasks"][0]["sql"] == "SELECT * FROM orders WHERE region = 'cn-east' LIMIT  50 "

                    # Scheduled run must reject runtime parameter overrides
                    sched.conf = {"parameters": {"region": "other"}}
                    try:
                        op.kw["conf"](context=ctx, jinja_env=None)
                        raise AssertionError("Scheduled override accepted")
                    except ValueError:
                        pass

                    # Manual run accepts declared override with single-quote escaping
                    manual = SimpleNamespace(run_type="manual", conf={"parameters": {"region": "o'hare", "limit": "10"}})
                    ctx["dag_run"] = manual
                    ctx["run_id"] = "uqp_run-0123456789ab"
                    mout = op.kw["conf"](context=ctx, jinja_env=None)
                    assert mout["parameters"] == {"limit": "10", "region": "o'hare"}
                    assert mout["tasks"][0]["sql"] == "SELECT * FROM orders WHERE region = 'o''hare' LIMIT  10 "

                    # Manual run rejects undeclared keys, Jinja, and non-numeric unquoted override
                    for bad in [{"extra": "1"}, {"region": "{{ ds }}"}, {"limit": "1 OR 1=1"}]:
                        manual.conf = {"parameters": bad}
                        try:
                            op.kw["conf"](context=ctx, jinja_env=None)
                            raise AssertionError(f"Bad override accepted: {bad}")
                        except ValueError:
                            pass
                """;
        var cases = WorkspaceJson.MAPPER.createArrayNode();
        for (ObjectNode plan : List.of(payload(), graphPayload())) {
            plan.put("maxConcurrentRuns", 4);
            plan.putObject("parameters").put("region", "cn-east").put("limit", "50");
            ((ObjectNode) plan.at("/tasks/0")).put("sql", "SELECT * FROM orders WHERE region = '${region}' LIMIT ${limit}");
            cases.add(render(plan));
        }
        runPython(check, cases);
    }

    @Test
    void generatedDagSupportsAirflow3AssetsHybridScheduleOutletsAndNativeParams()
            throws Exception
    {
        String check = """
                import ast, json, sys
                from contextlib import nullcontext
                from datetime import datetime, timedelta, timezone
                from types import SimpleNamespace

                class FakeAsset:
                    def __init__(self, uri):
                        self.uri = uri
                    def __and__(self, other):
                        return ("AND", self, other)
                    def __or__(self, other):
                        return ("OR", self, other)

                calls = []
                empties = []
                class Operator:
                    def __init__(self, task_id, **kw):
                        self.task_id, self.kw, self.parents = task_id, kw, []
                        calls.append(self)
                    def set_upstream(self, parent):
                        self.parents.append(parent.task_id)

                class FakeEmpty:
                    def __init__(self, task_id, **kw):
                        self.task_id, self.kw, self.parents = task_id, kw, []
                        empties.append(self)
                    def set_upstream(self, parent):
                        self.parents.append(parent.task_id)

                def instance(dt):
                    return SimpleNamespace(in_timezone=lambda z: dt.astimezone(timezone(timedelta(hours=8))))

                sys.modules["airflow.sdk"] = SimpleNamespace(DAG=lambda **kw: nullcontext(kw), Asset=FakeAsset)
                sys.modules["airflow.providers.standard.operators.trigger_dagrun"] = SimpleNamespace(TriggerDagRunOperator=Operator)
                sys.modules["airflow.providers.standard.operators.empty"] = SimpleNamespace(EmptyOperator=FakeEmpty)
                sys.modules["airflow.timetables.trigger"] = SimpleNamespace(CronTriggerTimetable=lambda cron, timezone: ("CRON", cron, timezone))
                sys.modules["airflow.timetables.assets"] = SimpleNamespace(AssetOrTimeSchedule=lambda timetable, assets: ("HYBRID", timetable, assets))
                sys.modules["pendulum"] = SimpleNamespace(datetime=lambda y, m, d, tz: tz, instance=instance)

                for source, mode in json.load(sys.stdin):
                    calls.clear()
                    empties.clear()
                    ns = {}
                    exec(compile(ast.parse(source), "asset_dag.py", "exec"), ns)
                    dag = ns["dag"]
                    assert dag["params"] == {"region": "cn-east"}
                    assert len(empties) == 1
                    emit = empties[0]
                    assert emit.task_id == "emit_uqp_assets"
                    assert emit.kw["trigger_rule"] == "all_success"
                    assert [a.uri for a in emit.kw["outlets"]] == ["uqp://sales/table/iceberg.dwd.order_fact"]
                    assert len(emit.parents) >= 1
                    if mode == "HYBRID":
                        assert dag["schedule"][0] == "HYBRID"
                        assert dag["schedule"][1] == ("CRON", "0 6 * * *", "Asia/Shanghai")
                        assert dag["schedule"][2][0] == "AND"
                    else:
                        assert dag["schedule"][0] == "OR"
                        # Verify asset_triggered run falls back to logical_date when data_interval_end is None
                        run = SimpleNamespace(run_type="asset_triggered", conf={}, start_date=datetime(2026, 12, 19, 1, tzinfo=timezone.utc))
                        ctx = {"dag_run": run, "run_id": "asset_triggered__2026-12-19T01:00:00Z",
                               "logical_date": datetime(2026, 12, 19, 1, tzinfo=timezone.utc),
                               "task": SimpleNamespace(task_id=calls[0].task_id)}
                        out = calls[0].kw["conf"](context=ctx, jinja_env=None)
                        assert out["businessDate"] == "2026-12-18"
                        assert out["parameters"] == {"region": "cn-east"}
                """;
        var cases = WorkspaceJson.MAPPER.createArrayNode();
        ObjectNode hybrid = graphPayload().put("scheduleCron", "0 6 * * *");
        hybrid.putObject("parameters").put("region", "cn-east");
        var htc = hybrid.putObject("triggerConfig").put("type", "CRON_OR_TABLE_UPDATE").put("assetLogic", "ALL");
        htc.putArray("assetInputs").add("iceberg.ods.orders").add("iceberg.ods.customers");
        htc.putArray("assetOutputs").add("iceberg.dwd.order_fact");
        cases.addArray().add(render(hybrid)).add("HYBRID");

        ObjectNode pureAsset = payload().put("scheduleCron", "");
        pureAsset.putObject("parameters").put("region", "cn-east");
        ((ObjectNode) pureAsset.at("/tasks/0")).put("queryId", "").put("sql", "SELECT DATE '${business_date}'").put("businessDateOffsetDays", -1);
        ((ObjectNode) pureAsset.at("/tasks/1")).put("queryId", "").put("sql", "INSERT INTO t SELECT DATE '${business_date}'").put("businessDateOffsetDays", -1);
        var ptc = pureAsset.putObject("triggerConfig").put("type", "TABLE_UPDATE").put("assetLogic", "ANY");
        ptc.putArray("assetInputs").add("iceberg.ods.orders").add("iceberg.ods.customers");
        ptc.putArray("assetOutputs").add("iceberg.dwd.order_fact");
        cases.addArray().add(render(pureAsset)).add("ASSET");

        runPython(check, cases);
    }

    private static void runPython(String check, JsonNode cases)
            throws Exception
    {
        java.nio.file.Path script = java.nio.file.Files.createTempFile("uqp-dag-check-", ".py");
        java.nio.file.Files.writeString(script, check, StandardCharsets.UTF_8);
        Process python = null;
        try {
            try {
                String executable = File.separatorChar == '\\' ? "python" : "python3";
                python = new ProcessBuilder(executable, "-I", "-S", "-B", "-X", "utf8", script.toString()).redirectErrorStream(true).start();
            }
            catch (IOException e) {
                abort("Python 3 unavailable for DAG syntax check");
                return;
            }
            try (var input = python.getOutputStream()) {
                input.write(WorkspaceJson.MAPPER.writeValueAsBytes(cases));
            }
            assertTrue(python.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, python.exitValue(), new String(python.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        }
        finally {
            if (python != null && python.isAlive()) python.destroyForcibly();
            java.nio.file.Files.deleteIfExists(script);
        }
    }
}
